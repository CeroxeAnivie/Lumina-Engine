"""Selector contracts using only toy files. No loader, GPU or child process."""
import json
import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import lighting_trial as trial


class TrialTest(unittest.TestCase):
    runtime_arg = '-Dtop.ceroxe.rt.rtxpt.runtime='
    deposit = 'RtrNativeFluxDeposit.bin'
    resolve = 'RtrNativeFluxResolve.bin'

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.game = self.root / 'synthetic game'
        self.args = ['java', self.runtime_arg + 'original', '-cp', 'fixture', 'Dummy']
        self.manifest = {}
        self.jar()
        self.put('runtime/' + trial.DLL, 'synthetic DLL')
        for blob, variant in [(self.deposit, 'fold'), (self.resolve, 'miss')]:
            for key in ('base', 'work', variant, 'work-' + variant):
                self.put(f'dx/{key}/{blob}', f'{key}/{blob}')
            self.put('runtime/' + trial.PS + blob, 'base/' + blob)
        (self.root / 'verified.json').write_text(json.dumps(self.manifest), encoding='utf8')

    def put(self, name, content):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content.encode())
        self.manifest[name] = trial.sha(path)

    def jar(self, omit=None):
        path = self.root / 'locked.jar'
        with zipfile.ZipFile(path, 'w') as z:
            for mask in (1, 2, 4, 7, 8, 9, 10, 12, 15):
                prefix = 'assets/luminaengine/shaders/precompiled/gl/'
                names = ['optical_receiver.continuous_sheet-flag.receiver_identity-flag']
                for a in range(2):
                    for b in range(2):
                        for coverage in ('continuous_sheet-flag', 'continuous_sheet-flag.cutout_witnesses-flag', 'cutout_layers-flag'):
                            names.append(f'terrain_shadow.{coverage}.debug_specular-0.directional_specular-{a}.'
                                         'float_gain-1.optical_diffuse-1.receiver_identity-flag')
                            names[-1] += f'.resolve_trial-{mask}.sun_penumbra-{b}.fsh.spv'
                names[0] += f'.resolve_trial-{mask}.fsh.spv'
                for i, name in enumerate(names):
                    if (mask, i) != omit:
                        z.writestr(prefix + name, b'fake SPV')
        self.manifest['locked.jar'] = trial.sha(path)

    def choose(self, name='off', mode='timing', input_id='scene'):
        return trial.choose(self.root, name, mode, input_id)

    def test_choices_select_exact_overlay_and_isolate_immutable_base(self):
        ids = set()
        for name in trial.TRIALS:
            for mode in trial.MODES:
                with self.subTest(trial=name, mode=mode):
                    spec = self.choose(name, mode)
                    work = mode == 'work'
                    self.assertEqual(spec['mask'], { 'signals': 1, 'layers': 2, 'background': 4, 'combined': 7, 'stack': 7 }.get(name, 0) + 8 * work)
                    self.assertEqual(spec['diagnostic'], mode != 'timing')
                    self.assertEqual(spec['resolveWork'], work)
                    self.assertNotIn(spec['artifact_id'], ids)
                    ids.add(spec['artifact_id'])
                    self.assertRegex(spec['artifact_id'], r'^[0-9a-f]{64}$')
                    self.assertEqual(spec['artifact_id'], self.choose(name, mode, 'different input')['artifact_id'])
                    runtime = trial.stage(self.root, spec)
                    self.assertEqual(trial.stage(self.root, spec), runtime)
                    self.assertEqual(runtime == self.root / 'runtime/bin', not work and name not in ('fold', 'miss', 'stack'))
                    for blob, variant in ((self.deposit, 'fold'), (self.resolve, 'miss')):
                        key = ('work-' if work else '') + variant if name in (variant, 'stack') else ('work' if work else 'base')
                        self.assertEqual(spec['overlays'][trial.PS + blob], f'dx/{key}/{blob}')
                        self.assertEqual((runtime.parent / trial.PS / blob).read_bytes(), f'{key}/{blob}'.encode())
                    trial.check(self.root, self.manifest)

    def test_flags_and_trigger_only_in_expected_modes(self):
        with patch.dict(os.environ, {}, clear=True):
            for name in trial.TRIALS:
                for mode in trial.MODES:
                    spec = self.choose(name, mode)
                    runtime = self.root / 'selected/bin'
                    profile = {'RTR_RTXPT_GPU_TIMING': '1'}
                    args, env = trial.launch_args(spec, self.game, runtime, self.args, profile)
                    self.assertIn(self.runtime_arg + str(runtime), args)
                    self.assertNotIn(self.runtime_arg + 'original', args)
                    self.assertEqual(self.args[1], self.runtime_arg + 'original')
                    self.assertEqual(profile, {'RTR_RTXPT_GPU_TIMING': '1'})
                    expected = dict(profile)
                    if name in ('miss', 'stack'):
                        expected['RTR_RTXPT_FLUX_MISS'] = '1'
                    if name in ('footprint', 'stack'):
                        expected['RTR_RTXPT_FOOTPRINT_FLUX'] = '1'
                    if name in ('regions', 'endpoints', 'stack'):
                        expected['RTR_RTXPT_REGIONAL_DIRECT'] = '1'
                    if name in ('endpoints', 'stack'):
                        expected['RTR_RTXPT_ENDPOINT_REGIONS'] = '1'
                    if mode == 'work':
                        expected.update(RTR_RTXPT_FLUX_WORK='1', RTR_RTXPT_DIRECT_TRACE='1',
                                        RTR_RTXPT_LIGHTING_BUDGET_TRACE=str(self.game / 'budget.csv'),
                                        RTR_RTXPT_BUDGET_TRIGGER=str(self.game / 'GO'))
                    self.assertEqual(env, expected)
                    for key, value in [('visibleSurfaceShadow', name in ('owners', 'stack')), ('visibleSurfaceAligned', name in ('owners', 'stack')),
                                       ('resolveWork', mode == 'work'), ('nativeReadyClock', mode == 'clock'),
                                       ('resolveTrial', 'combined' if name == 'stack' else name if name in trial.GL else 'off')]:
                        self.assertIn(f'-Dluminaengine.{key}={str(value).lower()}', args)
        self.assertFalse(self.game.exists())

    def test_rejects_invalid_selection_and_incomplete_gl_family(self):
        for arguments in (('bad', 'timing', 'x'), ('off', 'bad', 'x'), ('off', 'work', ' ')):
            with self.assertRaises(ValueError):
                self.choose(*arguments)
        self.jar(omit=(9, 8))
        with self.assertRaises(ValueError):
            self.choose('signals', 'work')
        self.choose('signals', 'timing')

    def test_missing_or_aliased_manifest_and_changed_selection(self):
        overlay = 'dx/fold/' + self.deposit
        for missing in ('runtime/' + trial.DLL, 'locked.jar', overlay, 'dx/base/' + self.deposit,
                        'runtime/' + trial.PS + self.deposit):
            manifest = self.manifest.copy()
            del manifest[missing]
            with self.subTest(missing=missing), self.assertRaises(ValueError):
                trial.choose(self.root, 'fold', 'timing', 'scene', manifest)
        alias = self.manifest | {overlay: self.manifest['dx/base/' + self.deposit]}
        with self.assertRaises(ValueError):
            trial.choose(self.root, 'fold', 'timing', 'scene', alias)
        missing_both = self.manifest.copy()
        del missing_both['dx/base/' + self.deposit], missing_both['runtime/' + trial.PS + self.deposit]
        with self.assertRaises(ValueError):
            trial.choose(self.root, 'fold', 'timing', 'scene', missing_both)
        for name, blob in (('fold', self.deposit), ('miss', self.resolve)):
            contaminated = self.manifest | {f'dx/work-{name}/{blob}': self.manifest[f'dx/{name}/{blob}']}
            with self.assertRaises(ValueError):
                trial.choose(self.root, name, 'work', 'scene', contaminated)
        spec = self.choose('fold')
        for patch_spec in ({'environment': {'RTR_RTXPT_FLUX_WORK': '1'}}, {'mode': 'work'}, {'trial': 'miss'},
                           {'overlays': {}}, {'artifact_id': '0' * 64}):
            with self.assertRaises(ValueError):
                trial.stage(self.root, spec | patch_spec)
        self.assertFalse((self.root / 'isolated').exists())

    def test_missing_stale_and_contaminated_cached_runtime(self):
        spec = self.choose('miss', 'work')
        runtime = trial.stage(self.root, spec)
        (runtime.parent / trial.PS / self.resolve).write_bytes(b'wrong blob')
        with self.assertRaises(ValueError):
            trial.stage(self.root, spec)
        for key in ('locked.jar', 'runtime/' + trial.DLL, 'dx/work-miss/' + self.resolve):
            path = self.root / key
            original = path.read_bytes()
            path.unlink()
            with self.assertRaises((ValueError, FileNotFoundError)):
                trial.stage(self.root, spec)
            path.write_bytes(original + b'stale')
            with self.assertRaises(ValueError):
                trial.stage(self.root, spec)
            path.write_bytes(original)

    def test_unexpected_vm_or_native_injection_rejected(self):
        spec = self.choose()
        with patch.dict(os.environ, {}, clear=True):
            for args, env in ((self.args[2:], {}), (self.args + [self.args[1]], {}),
                              (self.args + ['-Dluminaengine.resolveWork=true'], {}),
                              (self.args, {'rtr_rtxpt_flux_miss': '1'}),
                              (self.args, {'RTR_RTXPT_LIGHTING_BUDGET_TRACE': 'polluted.csv'})):
                with self.assertRaises(ValueError):
                    trial.launch_args(spec, self.game, self.root, args, env)
            for key in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS'):
                with patch.dict(os.environ, {key: '-Doverride=true'}), self.assertRaises(ValueError):
                    trial.launch_args(spec, self.game, self.root, self.args, {})


if __name__ == '__main__':
    unittest.main()
