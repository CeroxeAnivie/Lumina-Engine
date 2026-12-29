"""Offline contracts for the resolve-trial shaders: python tools/test_resolve_trials.py.

Replay just the scalar expressions that control these optimizations. Texture
reads, geometry and sorted layer lists are fixtures, not a GLSL implementation.
If a relevant GLSL statement changes shape, fail explicitly rather than test
an old Python copy of it. No GPU, game, compiler or third-party package needed.
"""

import ast
import math
import random
import re
import struct
import unittest
from dataclasses import dataclass
from pathlib import Path
from types import SimpleNamespace


CORE = Path(__file__).resolve().parents[1] / "src/main/resources/assets/luminaengine/shaders/core"


def source(name):
    return re.sub(r"//[^\n]*|/\*.*?\*/", "", (CORE / name).read_text(encoding="utf-8"), flags=re.S)


def capture(text, pattern):
    match = re.search(pattern, text, re.S)
    if match is None:
        raise AssertionError(f"Shader replay contract changed: {pattern}")
    return match[1] if len(match.groups()) == 1 else match.groups()


def function(text, name):
    start = re.search(rf"\b{name}\([^;{{}}]*\)\s*{{", text).end()
    braces = 1
    for token in re.finditer(r"[{}]", text[start:]):
        braces += 1 if token[0] == "{" else -1
        if braces == 0:
            return text[start:start + token.start()]
    raise AssertionError(f"Unterminated shader function: {name}")


def uint_bits(value):
    return struct.unpack("<I", struct.pack("<f", value))[0]


def float_bits(value):
    return struct.unpack("<f", struct.pack("<I", value))[0]


def f32(value):
    return float_bits(uint_bits(value))


def smoothstep(lo, hi, x):
    t = min(1.0, max(0.0, (x - lo) / (hi - lo)))
    return t * t * (3.0 - 2.0 * t)


def _glsl_divide(a, b):
    return a // b if type(a) is type(b) is int else a / b


def expression(text):
    # This deliberately small GLSL->Python subset is only for scalar expressions
    # from the checked-in shaders. Keep uint division integral while preserving
    # float division and the precedence of GLSL boolean operators.
    text = re.sub(r"\b(0[xX][0-9a-fA-F]+|[0-9]+)u\b", r"\1", text)
    text = re.sub(r"!(?!=)", " not ", text.replace("&&", " and ").replace("||", " or "))
    tree = ast.parse(text.strip(), mode="eval")

    class Divide(ast.NodeTransformer):
        def visit_BinOp(self, node):
            self.generic_visit(node)
            if isinstance(node.op, ast.Div):
                return ast.Call(ast.Name("divide", ast.Load()), [node.left, node.right], [])
            return node

    code = compile(ast.fix_missing_locations(Divide().visit(tree)), "shader expression", "eval")
    env = dict(__builtins__={}, divide=_glsl_divide, floatBitsToUint=uint_bits,
               uintBitsToFloat=float_bits, uint=int, int=int, max=max, smoothstep=smoothstep,
               vec3=float, mix=lambda a, b, t: a * (1.0 - t) + b * t)
    return lambda **values: eval(code, env, values)


def expr(text, pattern):
    return expression(capture(text, pattern))


class DepthCodec:
    def __init__(self, trial):
        encode = function(trial, "signedEvidence")
        decode = function(trial, "evidenceDepth")
        self.encode_exp = expr(encode, r",\s*e\s*=([^;]+);")
        self.skip_encode = expr(encode, r"if\s*\((.*?)\)\s*return\s+z\s*;")
        self.code = expr(encode, r"\bcode\s*=([^;]+);")
        self.encode_value = expr(encode, r"return\s+(uintBitsToFloat[^;]+);")
        self.mask = expr(function(trial, "evidenceMask"), r"return\s+([^;]+);")
        self.skip_decode = expr(decode, r"if\s*\((.*?)\)\s*return\s+z\s*;")
        self.decode_raw = expr(decode, r"\braw\s*=([^;]+);")
        self.decode_exp = expr(decode, r"\be\s*=([^;]+);")
        self.decode_value = expr(decode, r"return\s+(uintBitsToFloat[^;]+);")

    def encode(self, z, mask):
        raw = uint_bits(z)
        e = self.encode_exp(raw=raw)
        if self.skip_encode(e=e, z=z):
            return z
        code = self.code(e=e, filterMask=mask)
        return self.encode_value(raw=raw, code=code)

    def decode(self, z):
        if self.skip_decode(z=z):
            return z
        raw = self.decode_raw(z=z)
        return self.decode_value(raw=raw, e=self.decode_exp(raw=raw))


class SignalReplay:
    def __init__(self, surface, terrain, producer):
        full = function(producer, "fullLight")
        self.full_alpha = expr(full, r"return\s+(value\.a\s*==[^&]+)&&")
        filterable = function(producer, "filterable").split("#else")[0]
        self.keep_masks = [expression(capture(filterable, rf"{check}[^;]*?filterMask\s*&=\s*([^;]+);"))()
                           for check in ("InSampler", "abs\\(e.r\\)", "IndirectSampler", "SpecularSampler")]
        self.initial_mask = expr(producer, r"\bfilterMask\s*=([^;]+);")()
        self.contour_ok = expr(filterable, r"if\s*\(!\((abs\(e\.r\).*?)\)\s*\)\s*{")
        self.shared = expr(surface, r"\bsharedSheet\s*=\s*(proof[^;]+);")
        self.link_mask = expr(surface, r"if\s*\(sharedSheet\)\s*fast\s*=([^;]+);")
        self.hardware = []
        self.hardware_mass = []
        for sampler, field, axis in zip(("InSampler", "IndirectSampler", "SpecularSampler"),
                                        ("direct", "indirect", "reflection"), "xyz"):
            guard, mass = capture(surface, rf"if\s*\((\(fast&[^{{]+)\)\s*{{\s*result\.{field}"
                                  rf"\s*=\s*textureLod\({sampler},[^;]+;\s*result\.mass\.{axis}\s*=([^;]+);")
            # Pre-resolve texture dimensions in the fixture, not vector math.
            guard = re.sub(r"all\(equal\(textureSize\(\w+,0\),grid\)\)", "sameGrid", guard)
            guard = guard.replace("EvidenceFlags.x!=0", "indirectEnabled")
            self.hardware.append(expression(guard))
            self.hardware_mass.append(expression(mass)())
        self.manual = [expr(surface, pattern) for pattern in (
            r"if\s*\((\(fast&[^;]+)\)continue;",
            r"hasIndirect=hasIndirect&&([^;]+);",
            r"hasReflection=hasReflection&&([^;]+);",
        )]
        self.fast_return = expr(surface, r"if\s*\((fast==[^)]+)\)\s*{")
        self.contours = expr(surface, r"contours=contours&&([^;]+);")
        self.direct_normalize = expr(surface, r"if\s*\((\(fast&[^\n]+)\)\s*#endif\s*result\.direct=supportedGain")
        self.alpha_ok = [expr(surface, rf"if\(validLight\({value}\.rgb\)&&([^{{]+)\)\s*{{")
                         for value in ("irradiance", "spec")]
        self.term = [expr(surface.replace(".rgb", ".channel"), pattern) for pattern in (
            r"sum\s*\+=([^;]+);",
            r"result\.indirect\s*\+=([^;]+);",
            r"result\.reflection\s*\+=([^;]+);",
        )]
        self.mass = [expr(surface, rf"result\.mass\.{axis}\s*\+=([^;]+);") for axis in "xyz"]
        support = expr(function(terrain, "evidenceSupport"), r"return\s+([^;]+);")
        self.support = lambda mass: support(mass=mass)
        self.gain = expr(function(terrain, "supportedGain"), r"return\s+(mix[^;]+);")
        self.additive = [expr(surface, rf"result\.{field}\s*\*=([^;]+);")
                         for field in ("indirect", "reflection")]

    def certify(self, taps, contour):
        mask = self.initial_mask
        for triplet in taps:
            for bit, (channel, alpha) in enumerate(triplet):
                if not (math.isfinite(channel) and channel >= 0 and self.full_alpha(value=SimpleNamespace(a=alpha))):
                    mask &= self.keep_masks[(0, 2, 3)[bit]]
        if not self.contour_ok(abs=abs, e=SimpleNamespace(r=contour[0], g=contour[1])):
            mask &= self.keep_masks[1]
        return mask

    def resolve(self, taps, weights, proof, codec, enabled=(True, True, True), same_grid=(True, True, True)):
        fast = self.link_mask(proof=proof, evidenceMask=lambda z: codec.mask(z=z)) if self.shared(proof=proof) else 0
        out, mass = [1.0, 0.0, 0.0], [0.0] * 3
        for i in range(3):
            if self.hardware[i](fast=fast, sameGrid=same_grid[i], indirectEnabled=enabled[i]):
                out[i] = sum(weight * tap[i][0] for weight, tap in zip(weights, taps))
                mass[i] = self.hardware_mass[i]
        if self.fast_return(fast=fast):
            return out, mass
        manual = [not self.manual[0](fast=fast), *(f(fast=fast) for f in self.manual[1:])]
        sums = [0.0] * 3
        for i in range(3):
            if not (manual[i] and enabled[i] and same_grid[i]):
                continue
            for weight, tap in zip(weights, taps):
                value = SimpleNamespace(channel=tap[i][0], a=tap[i][1])
                valid_alpha = value.a == 1.0 if i == 0 else self.alpha_ok[i - 1](irradiance=value, spec=value)
                if math.isfinite(value.channel) and value.channel >= 0 and valid_alpha:
                    sums[i] += self.term[i](weight=weight, gain=value.channel, irradiance=value, spec=value)
                    mass[i] += self.mass[i](weight=weight)
        if self.direct_normalize(fast=fast):
            out[0] = self.gain(sum=sums[0], mass=mass[0], evidenceSupport=self.support)
        result = SimpleNamespace(mass=SimpleNamespace(**dict(zip("xyz", mass))))
        for i in (1, 2):
            if manual[i]:
                out[i] = sums[i]
            out[i] *= self.additive[i - 1](result=result, evidenceSupport=self.support)
        return out, mass


@dataclass(frozen=True)
class Layer:
    depth: float
    alpha: int
    light: float = 1.0  # shaded linear channel before display encoding
    eligible: bool = True  # original alpha test, not rederived from the byte


class CutoutReplay:
    def __init__(self, terrain, cutout, layers):
        opaque = re.sub(r"\bWORK\([^)]*\)", "", function(terrain, "main"))
        composite = re.sub(r"\bWORK\([^)]*\)", "", function(cutout, "main"))
        self.prefix_eligible = expr(opaque, r"if\s*\((\(entry>>[^\n]+)\)\s*{")
        self.prefix_cap = expr(opaque, r"for\s*\(int n=0;\s*n\s*<\s*([^&]+)&&")()
        self.prefix_floor = expr(opaque, r"if\s*\((front\.depth[^\n]+)\)break;")
        self.prefix_duplicate = expr(opaque, r"if\s*\((front\.depth[^\n]+?)\)\s*{?\s*continue;")
        self.prefix_step = expr(opaque.replace("unpackUnorm4x8(front.colour).a", "alpha"),
                                r"remaining\s*\*=([^;]+);")
        self.prefix_stop = expr(opaque, r"if\s*\((remaining[^\n]+)\)break;")
        self.prefix_skip = expr(opaque, r"if\s*\((remaining[^\n]+)\)\s*{")
        self.loop_guard = expr(composite, r"for\(uint visit=0u;\s*(.*?);visit\+\+\)")
        self.capacity = expr(layers, r"\bMAX_LAYERS\s*=([^;]+);")()
        self.cap_chain = expr(layers, r"\bSATURATED_CHAIN\s*=([^;]+);")(MAX_LAYERS=self.capacity)
        self.index_mask = expr(layers, r"\bINDEX_MASK\s*=([^;]+);")()
        self.fallback = expr(function(layers, "cutoutRasterFallback"), r"return\s+([^;]+);")
        self.floor = expr(composite, r"if\s*\((node\.depth[^\n]+)\)break;")
        self.duplicate = expr(composite, r"if\s*\((node\.depth[^\n]+?)\)\s*{?\s*continue;")
        self.zero = expr(composite, r"if\s*\((c\.a[^\n]+?)\)\s*{?\s*continue;")
        self.spill_alpha = expr(composite, r"if\(rasterFallback\)c\.a\s*=([^;]+);")()
        self.open_step = expr(composite, r"open\s*\*=([^;]+);")
        self.contribution = expr(composite, r"result\s*\+=([^;]+);")
        self.background_skip = expr(composite, r"if\s*\((open[^\n]+?)\)\s*{\s*fragColor=")
        self.spill_floor = expr(function(cutout, "fallbackOwner"), r"if\s*\((winner\.depth[^\n]+)\)owner=SPILL_INDEX;")
        self.owner_threshold = expr(composite, r"if\s*\((owner==[^\n]+)\)\s*{")

    def raster_fallback(self, count, spill, exhausted):
        # GLSL '~' applies to a uint; entry is nonnegative, so masking with
        # Python's infinite-width complement yields the same low 32 bits.
        entry = (self.cap_chain if spill else count << 24) | int(count > 0)
        return entry, self.fallback(overflows=int(spill or exhausted), firstNode=[entry], pixel=0,
                                    INDEX_MASK=self.index_mask, SATURATED_CHAIN=self.cap_chain,
                                    exhaustedBank=lambda _: exhausted)

    def prefix(self, chain, solid, spill=False, exhausted=False):
        entry, fallback = self.raster_fallback(len(chain), spill, exhausted)
        remaining, ceiling = f32(1.0), 0xffffffff
        if not self.prefix_eligible(entry=entry, cutoutRasterFallback=lambda _: fallback, address=0):
            return False, remaining
        for layer in chain[:self.prefix_cap]:
            front = SimpleNamespace(depth=uint_bits(layer.depth))
            if self.prefix_floor(front=front, z=solid):
                break
            if self.prefix_duplicate(front=front, ceiling=ceiling):
                continue
            ceiling = front.depth
            remaining = f32(remaining * f32(self.prefix_step(alpha=f32(layer.alpha / 255.0))))
            if self.prefix_stop(remaining=remaining):
                break
        return self.prefix_skip(remaining=remaining), remaining

    def composite(self, chain, solid, spill=None, exhausted=False):
        _, fallback = self.raster_fallback(len(chain), spill is not None, exhausted)
        open_, ceiling = f32(1.0), 0xffffffff
        owner, shaded, result = 0, [], 0.0
        floor_depth = uint_bits(solid)
        if fallback:
            # Fixture uses distinct depths for eligible fallback candidates;
            # ordering of equal-depth fallback material packets is out of scope.
            candidates = [(i, layer) for i, layer in enumerate(chain, 1)
                          if layer.eligible and layer.depth > solid]
            if spill is not None and self.spill_floor(winner=SimpleNamespace(depth=uint_bits(spill.depth)),
                                                      floorDepth=floor_depth):
                candidates.append((self.index_mask, spill))
            chain = [max(candidates, key=lambda pair: pair[1].depth)] if candidates else []
        else:
            chain = list(enumerate(chain, 1))
        for visit, (index, layer) in enumerate(chain):
            if not self.loop_guard(visit=visit, MAX_LAYERS=self.capacity, cursor=index, open=open_):
                break
            node = SimpleNamespace(depth=uint_bits(layer.depth))
            if not fallback:
                if self.floor(node=node, floorDepth=floor_depth):
                    break
                if self.duplicate(node=node, ceiling=ceiling):
                    continue
                ceiling = node.depth
            c = SimpleNamespace(a=self.spill_alpha if fallback else f32(layer.alpha / 255.0))
            if self.zero(c=c):
                continue
            shaded.append(index)
            # Layer.light is the already-decoded and clamped shading fixture.
            result += self.contribution(open=open_, c=c, fragColor=SimpleNamespace(rgb=layer.light),
                                        clamp=lambda x, lo, hi: x, srgb_to_linear=lambda x: x)
            open_ = f32(open_ * f32(self.open_step(c=c)))
            if self.owner_threshold(owner=owner, open=open_):
                owner = index
        return shaded, owner, open_, self.background_skip(open=open_), result


class QuadReplay:
    def __init__(self, surface, correspondence):
        load = function(correspondence, "loadReceiverPlane")
        resolve = function(surface, "resolveSurface")
        reset = capture(resolve, r"if\s*\(any\(notEqual\(lastQuad,base\)\)\)\s*{([^}]+)}")
        self.set_base = expr(reset, r"lastQuad\s*=([^;]+);")
        self.clear = expr(reset, r"residentPlanes\s*=([^;]+);")
        self.local = expr(load, r"\blocal\s*=([^;]+);")
        self.slot = expr(load, r"\bi\s*=\s*local\s*\?\s*([^:]+):")
        self.hit = expr(load, r"if\s*\((local[^{}]+)\)\s*{WORK\(36\)")
        self.store = expr(load, r"residentPlanes\s*\|=([^;]+);")
        self.read_depth = expr(load, r"plane\.w\s*=\s*(evidenceDepth[^;]+);")
        self.strict_depth = expr(function(correspondence, "sameSurface"),
                                 r"if\s*\((!finite4\(plane\)[^\n]+)\)return\s+0\.;")
        self.base, self.resident, self.slots = None, 0, [None] * 4
        self.fetches = []

    def start(self, base):
        if self.base != base:
            self.base, self.resident = self.set_base(base=base), self.clear()

    def get(self, cell, planes, codec):
        q = SimpleNamespace(x=cell[0] - self.base[0], y=cell[1] - self.base[1])
        local = self.local(q=q, ivec2=int, inside=lambda p, n: 0 <= p.x < n and 0 <= p.y < n)
        i = self.slot(q=q) if local else 0
        if self.hit(local=local, residentPlanes=self.resident, i=i):
            return self.slots[i]
        self.fetches.append(cell)
        plane = SimpleNamespace(w=planes[cell])
        value = self.read_depth(plane=plane, evidenceDepth=codec.decode)
        if local:
            self.slots[i] = value
            self.resident |= self.store(i=i)
        return value

    def strict_can_match(self, depth):
        return not self.strict_depth(plane=SimpleNamespace(w=depth), finite4=lambda p: math.isfinite(p.w))


class ResolveTrialsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        surface = source("surface_resolve.glsl")
        terrain = source("terrain_shadow.fsh")
        correspondence = source("surface_correspondence.glsl")
        cls.codec = DepthCodec(source("resolve_trial.glsl"))
        cls.signal = SignalReplay(surface, terrain, source("optical_receiver.fsh"))
        cls.cutout = CutoutReplay(terrain, source("cutout_resolve.glsl"), source("cutout_layers.glsl"))
        cls.quad_sources = surface, correspondence

    def test_codec_all_exponent_mask_pairs_are_disjoint_normal_and_lossless(self):
        exponents = set()
        randomizer = random.Random(71)
        mantissas = [0, 1, 0x7ffffe, 0x7fffff, *(1 << i for i in range(23)),
                     *(randomizer.randrange(1 << 23) for _ in range(16))]
        for mask in range(8):
            for exponent in range(97, 128):
                with self.subTest(mask=mask, exponent=exponent):
                    z = float_bits(exponent << 23)
                    code = (uint_bits(self.codec.encode(z, mask)) >> 23) & 255
                    self.assertNotIn(code, exponents)
                    exponents.add(code)
                    for fraction in mantissas:
                        raw = (exponent << 23) | fraction
                        z = float_bits(raw)
                        signed = self.codec.encode(z, mask)
                        self.assertLess(signed, 0)
                        self.assertTrue(math.isfinite(signed))
                        self.assertEqual(code, (uint_bits(signed) >> 23) & 255)
                        self.assertEqual(fraction, uint_bits(signed) & 0x7fffff)
                        self.assertEqual(mask, self.codec.mask(z=signed))
                        self.assertEqual(raw, uint_bits(self.codec.decode(signed)))
        self.assertEqual(set(range(1, 249)), exponents)

    def test_depth_outside_certificate_stays_on_strict_path(self):
        # Includes +/-0, lowest and highest positive subnormal, the two
        # adjacent normal exponents, finite extremes and positive specials.
        for raw in (0, 0x80000000, 1, 0x7fffff, 0x800000, (97 << 23) - 1,
                    128 << 23, 0x7f7fffff, 0x7f800000, 0x7fc00000):
            for mask in range(8):
                with self.subTest(raw=f"{raw:08x}", mask=mask):
                    signed = self.codec.encode(float_bits(raw), mask)
                    self.assertEqual(raw, uint_bits(signed))
                    self.assertFalse(self.signal.shared(proof=signed))
                    self.assertEqual(raw, uint_bits(self.codec.decode(signed)))
        # Exponent 127 also holds values above 1. That does not make them
        # admissible input: both the producer and strict receiver guard range.
        cache = QuadReplay(*self.quad_sources)
        admitted_by_producer = expr(function(source("optical_receiver.fsh"), "certifySheet"),
                                    r"if\s*\(!\((b\.w[^\n]+)\)\)\s*\{?\s*(?:WORK\(58\)\s*)?return\s+false;")
        for depth, accepted in ((0., False), (float_bits(1), True), (1., True),
                                (float_bits(0x3f800001), False), (float("inf"), False)):
            self.assertEqual(accepted, admitted_by_producer(b=SimpleNamespace(w=depth)))
            self.assertEqual(accepted, cache.strict_can_match(depth))

    def test_partial_filter_uses_only_each_channels_own_mass_and_alpha(self):
        # Spatial weights for fx=.25, fy=.6; unequal weights and distinct
        # missing taps catch donor-mass, double-normalization and alpha bugs.
        weights = (.30, .10, .45, .15)
        full = [(2., 7., 19.), (.4, 11., 23.), (4., 13., 29.), (8., 17., 31.)]
        defects = ({0: 0., 2: 0., 3: 0.}, {1: .5, 2: 0., 3: 0.},
                   {0: 0., 1: 2., 2: float("nan")})
        for mask in range(8):
            with self.subTest(mask=mask):
                taps = [[(value, 1. if mask & (1 << i) else defects[i].get(j, 1.))
                         for i, value in enumerate(row)] for j, row in enumerate(full)]
                self.assertEqual(mask, self.signal.certify(taps, (1., 0.)))
                proof = self.codec.encode(.25, mask)
                actual, masses = self.signal.resolve(taps, weights, proof, self.codec)
                strict, strict_masses = self.signal.resolve(taps, weights, .25, self.codec)
                for i, (actual_i, mass) in enumerate(zip(actual, masses)):
                    valid = [(w, v, a) for w, tap in zip(weights, taps) for v, a in [tap[i]]
                             if (a == 1 if i == 0 else (0 < a <= 1 if i == 1 else 0 <= a <= 1))]
                    expected_mass = sum(w for w, _, _ in valid)
                    mean = sum(w * v * a for w, v, a in valid) / expected_mass
                    t = min(expected_mass / .4, 1.)
                    trust = t ** 2 * (3. - 2. * t)
                    neutral = 1. if i == 0 else 0.
                    self.assertAlmostEqual(expected_mass, mass)
                    self.assertAlmostEqual(neutral + trust * (mean - neutral), actual_i)
                    self.assertAlmostEqual(strict[i], actual_i)
                    self.assertAlmostEqual(strict_masses[i], mass)

    def test_contour_and_optional_samplers_cannot_grant_other_channel_support(self):
        taps = [[(2., 1.), (11., 1.), (37., 1.)]] * 4
        for contour in ((1.5, 0.), (0., -5.), (-3., 0.)):
            self.assertEqual(6, self.signal.certify(taps, contour))
        for mask in range(8):
            self.assertEqual(not (mask & 1), self.signal.contours(fast=mask))
        out, mass = self.signal.resolve(taps, (.25,) * 4, self.codec.encode(.25, 7), self.codec,
                                        enabled=(True, False, True), same_grid=(True, True, False))
        self.assertEqual([2., 0., 0.], out)
        self.assertEqual([1., 0., 0.], mass)
        absent = [[(float("inf"), 1.), (float("nan"), 1.), (-1., 1.)]] * 4
        self.assertEqual(0, self.signal.certify(absent, (0., 0.)))
        self.assertEqual(([1., 0., 0.], [0., 0., 0.]),
                         self.signal.resolve(absent, (.25,) * 4, self.codec.encode(.25, 0), self.codec))

    def test_prefix_stops_at_compositor_budget_before_proving_quarter_code(self):
        cutoff = .25 / (255. * 12.92)
        stop = .5 / (255. * 12.92)
        self.assertTrue(self.cutout.background_skip(open=cutoff))
        self.assertFalse(self.cutout.background_skip(open=math.nextafter(cutoff, math.inf)))
        self.assertTrue(self.cutout.prefix_stop(remaining=stop))
        self.assertFalse(self.cutout.loop_guard(visit=0, MAX_LAYERS=96, cursor=1, open=stop))
        self.assertTrue(self.cutout.loop_guard(visit=0, MAX_LAYERS=96, cursor=1,
                                              open=math.nextafter(stop, math.inf)))
        chain = [Layer(.9, 252), Layer(.8, 252), Layer(.7, 254)]
        skip, remaining = self.cutout.prefix(chain, .2)
        self.assertLess(cutoff, remaining)
        self.assertLess(remaining, stop)
        self.assertFalse(skip)  # third layer must not be counted in the proof
        self.assertEqual(([1, 2], 1, remaining, False), self.cutout.composite(chain, .2)[:4])
        chain = [Layer(.9, 253), Layer(.8, 253), Layer(.7, 1)]
        skip, remaining = self.cutout.prefix(chain, .2)
        self.assertLess(remaining, cutoff)
        self.assertTrue(skip)
        self.assertEqual(([1, 2], 1, remaining, True), self.cutout.composite(chain, .2)[:4])

    def test_prefix_respects_reverse_depth_coplanar_zero_and_layer_limit(self):
        for chain, solid, shaded in (
            ([Layer(.9, 253), Layer(.9, 252), Layer(.8, 2)], .2, [1, 3]),
            ([Layer(.9, 253), Layer(.8, 254), Layer(.7, 253)], .8, [1]),
            ([Layer(.9, 253), Layer(.8, 0)], .2, [1]),
            ([Layer(.9, 0), Layer(.8, 0)], .2, []),
            ([Layer(.9, 254)], .2, [1]),
            ([Layer(.9, 253)] + [Layer(.9, 250)] * 3 + [Layer(.8, 253)], .2, [1, 5]),
        ):
            with self.subTest(chain=chain, solid=solid):
                self.assertFalse(self.cutout.prefix(chain, solid)[0])
                self.assertEqual(shaded, self.cutout.composite(chain, solid)[0])

    def test_prefix_vetoes_spill_and_exhaustion_and_uses_strict_fallback(self):
        chain = [Layer(.9, 253, light=.1, eligible=False), Layer(.7, 253, light=.2)]
        self.assertTrue(self.cutout.prefix(chain, .2)[0])
        self.assertFalse(self.cutout.prefix(chain, .2, spill=True)[0])
        self.assertFalse(self.cutout.prefix(chain, .2, exhausted=True)[0])
        self.assertEqual(([2], 2, 0., True, .2), self.cutout.composite(chain, .2, exhausted=True))
        spill = Layer(.8, 180, light=.7)
        self.assertEqual(([self.cutout.index_mask], self.cutout.index_mask, 0., True, .7),
                         self.cutout.composite(chain, .2, spill=spill))
        self.assertEqual(([2], 2, 0., True, .2), self.cutout.composite(chain, .2, spill=Layer(.2, 180)))

    def test_opaque_skip_is_conservative_for_actual_uncomposited_background(self):
        def srgb(linear):
            return 12.92 * linear if linear <= .0031308 else 1.055 * linear ** (1. / 2.4) - .055

        rng = random.Random(426)
        proofs = 0
        for _ in range(500):
            depths = sorted(rng.choices(range(2, 20), k=rng.randrange(2, 9)), reverse=True)
            chain = sorted((Layer(d / 20, rng.randrange(244, 255), rng.random()) for d in depths),
                           key=lambda node: (node.depth, node.alpha), reverse=True)
            solid = rng.randrange(0, 12) / 20
            skip, bound = self.cutout.prefix(chain, solid)
            _, _, remaining, skip_bg, result = self.cutout.composite(chain, solid)
            if not skip:
                continue
            proofs += 1
            self.assertTrue(skip_bg)
            self.assertLessEqual(remaining, bound)
            for base in (0., result, .0031308, max(0., 1. - remaining)):
                self.assertLessEqual(abs(srgb(base + remaining) - srgb(base)) * 255., .25)
        self.assertGreater(proofs, 10)

    def test_cross_layer_quad_never_reuses_slot_for_different_base(self):
        cache = QuadReplay(*self.quad_sources)
        planes = {(x, y): self.codec.encode((x + 1 + 3 * y) / 32., (x + y) % 8)
                  for x in range(3) for y in range(3)}
        for base in ((0, 0), (0, 0), (1, 0), (1, 1), (0, 0)):
            cache.start(base)
            for dx, dy in ((1, 1), (0, 0), (1, 0), (0, 1)):
                cell = base[0] + dx, base[1] + dy
                self.assertEqual((cell[0] + 1 + 3 * cell[1]) / 32., cache.get(cell, planes, self.codec))
        self.assertEqual(16, len(cache.fetches))  # same base shares raw data, changed base reloads
        self.assertEqual(9 / 32., cache.get((2, 2), planes, self.codec))  # nonlocal strict fetch
        self.assertEqual(1 / 32., cache.get((0, 0), planes, self.codec))
        self.assertEqual(17, len(cache.fetches))


if __name__ == "__main__":
    unittest.main()
