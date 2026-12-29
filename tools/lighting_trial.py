"""Offline, fail-closed selector for one isolated lighting experiment. Never launches a client."""
import hashlib
import json
import os
import shutil
import tempfile
import zipfile
from pathlib import Path

GL = {'signals': 1, 'layers': 2, 'background': 4, 'combined': 7}
TRIALS = ('off', *GL, 'fold', 'miss', 'owners', 'footprint', 'regions', 'endpoints', 'stack')
MODES = ('timing', 'work', 'clock')
PS = 'bin/AdapterShaders/app/ProcessingPasses/'
DLL = 'bin/rtrenderer_rtxpt.dll'


def sha(path):
    with path.open('rb') as file:
        return hashlib.file_digest(file, 'sha256').hexdigest()


def check(root, hashes):
    for name, digest in hashes.items():
        file = root / name
        if not file.is_file() or sha(file) != digest:
            raise ValueError(f'Unverified or stale lighting artifact: {name}')


def choose(root, trial, mode, input_id, manifest=None):
    if trial not in TRIALS or mode not in MODES or not input_id.strip():
        raise ValueError('Unknown trial/mode or missing input identity')
    manifest = manifest if manifest is not None else json.loads((root / 'verified.json').read_text('utf8'))
    if 'runtime/' + DLL not in manifest or 'locked.jar' not in manifest:
        raise ValueError('Missing runtime identity')
    audit = mode == 'work'
    stack = trial == 'stack'
    gl = 'combined' if stack else trial if trial in GL else 'off'
    mask = GL.get(gl, 0) | (8 if audit else 0)
    if mask:
        with zipfile.ZipFile(root / 'locked.jar') as z:
            names = [n for n in z.namelist() if '/precompiled/gl/' in n and f'.resolve_trial-{mask}.' in n]
            if len(set(names)) != 13 or len(names) != 13 or not any('/optical_receiver.' in n for n in names):
                raise ValueError(f'Incomplete GL shader family for mask {mask}')
    files = {k[8:]: v for k, v in manifest.items() if k.startswith('runtime/')}
    overlays = {}
    for role, variant in [('Deposit', 'fold'), ('Resolve', 'miss')]:
        key = ('work-' if audit else '') + variant if stack or trial == variant else ('work' if audit else 'base')
        blob = f'RtrNativeFlux{role}.bin'
        path = PS + blob
        source = f'dx/{key}/{blob}'
        if path not in files or files[path] != manifest.get(f'dx/base/{blob}') or source not in manifest:
            raise ValueError(f'Broken DXIL manifest: {source}')
        family = [manifest.get(f'dx/{prefix}/{blob}') for prefix in ('base', variant, 'work', 'work-' + variant)]
        if None in family or len(set(family)) != 4:
            raise ValueError(f'Candidate DXIL aliases baseline: {source}')
        overlays[path] = source
        files[path] = manifest[source]
    env = {}
    if stack or trial == 'miss': env['RTR_RTXPT_FLUX_MISS'] = '1'
    if stack or trial == 'footprint': env['RTR_RTXPT_FOOTPRINT_FLUX'] = '1'
    if stack or trial in ('regions', 'endpoints'): env['RTR_RTXPT_REGIONAL_DIRECT'] = '1'
    if stack or trial == 'endpoints': env['RTR_RTXPT_ENDPOINT_REGIONS'] = '1'
    if audit: env.update(RTR_RTXPT_FLUX_WORK='1', RTR_RTXPT_DIRECT_TRACE='1')
    props = {'resolveTrial': gl, 'resolveWork': audit,
             'visibleSurfaceShadow': stack or trial == 'owners', 'visibleSurfaceAligned': stack or trial == 'owners',
             'nativeReadyClock': mode == 'clock'}
    vm = ['-Dluminaengine.' + k + '=' + str(v).lower() for k, v in props.items()]
    spec = dict(trial=trial, mode=mode, diagnostic=mode != 'timing', resolveWork=audit,
                mask=mask, jar=manifest['locked.jar'], runtime_files=files, overlays=overlays,
                vm=vm, environment=env)
    spec['artifact_id'] = hashlib.sha256(json.dumps(spec, sort_keys=True).encode()).hexdigest()
    spec['input_id'] = input_id
    return spec


def stage(root, spec):
    """Never patch a shared runtime: atomically publish a fresh, content-addressed copy."""
    root = root.resolve()
    manifest = json.loads((root / 'verified.json').read_text('utf8'))
    if spec != choose(root, spec['trial'], spec['mode'], spec['input_id'], manifest):
        raise ValueError('Selection does not match manifest')
    check(root, manifest)
    runtime = root / 'runtime'
    if any('/base/' not in v for v in spec['overlays'].values()):
        folder = root / 'isolated'
        folder.mkdir(exist_ok=True)
        tag = hashlib.sha256(json.dumps(spec['runtime_files'], sort_keys=True).encode()).hexdigest()
        dst = folder / tag[:20]
        if not dst.exists():
            with tempfile.TemporaryDirectory(dir=folder) as tmp:
                tree = Path(tmp) / 'runtime'
                shutil.copytree(runtime, tree)
                for name, source in spec['overlays'].items():
                    shutil.copy2(root / source, tree / name)
                check(tree, spec['runtime_files'])
                tree.rename(dst)
        runtime = dst
    check(runtime, spec['runtime_files'])
    return runtime / 'bin'


def launch_args(spec, game, runtime, args, env):
    if any(os.environ.get(k) for k in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS')):
        raise ValueError('Unexpected JVM option injection')
    runtime_key = '-Dtop.ceroxe.rt.rtxpt.runtime='
    if sum(v.startswith(runtime_key) for v in args) != 1:
        raise ValueError('Runtime override missing or ambiguous')
    if any(v.split('=', 1)[0] in {x.split('=', 1)[0] for x in spec['vm']} for v in args):
        raise ValueError('Conflicting lighting trial property')
    args = [runtime_key + str(runtime) if v.startswith(runtime_key) else v for v in args]
    args[1:1] = spec['vm']
    allowed = {'RTR_RTXPT_GPU_PROFILE', 'RTR_RTXPT_GPU_TIMING', 'RTR_RTXPT_GPU_PROFILE_STRIDE', 'RTR_RTXPT_GPU_STAGE_TIMING'}
    extra = [k for k in env if k.upper().startswith('RTR_RTXPT_') and k.upper() not in allowed]
    if extra:
        raise ValueError(f'Unexpected native overrides: {extra}')
    env = {**env, **spec['environment']}
    if spec['resolveWork']:
        env.update(RTR_RTXPT_LIGHTING_BUDGET_TRACE=str(game / 'budget.csv'), RTR_RTXPT_BUDGET_TRIGGER=str(game / 'GO'))
    return args, env
