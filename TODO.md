# LiteRT-LM Yocto Port — Status & Remaining Work

## Current Status: Working (with limitations)

- **Inference runs** on Cortex-A53 (Broadcom Brahma-B53, ARMv8.0)
- **XNNPACK weight cache disabled** — causes segfault, needs fixing
- **Post-ARMv8.0 XNNPACK extensions disabled** (DOTPROD, FP16 vector, I8MM, BF16, SME)
- Performance: ~0.5-2 tok/s on 4-core A53 @ 100 BogoMIPS with 135M model

## How to Re-enable Weight Cache

The weight cache (`offset_to_addr` mechanism) is disabled via:

```bash
# In do_compile:prepend (line ~103):
sed -i 's/if (weight_cache_file.ok())/if (false \&\& weight_cache_file.ok())/' \
    "${S}/runtime/executor/llm_executor_settings_utils.cc"
```

To re-enable, remove that sed block and fix the underlying issue described below.

### Root Cause

The recipe strips XNNPACK's `weight_cache_schema_generated.h` (flatbuffer schema)
and all code that uses it. This removes the loops in `MMapWeightCacheProvider::Load()`
and `LoadLastBuildStep()` that populate `offset_to_addr_` — a map from file offsets
to mmap'd memory addresses.

At runtime, after weights are packed and the cache file is mmap'd, XNNPACK calls
`OffsetToAddr(offset)` to convert file offsets back to memory pointers. With an
empty map, the original code ABORTs.

A fallback was added (computing `handle.data() + offset` from mmap handles), but
it returns incorrect addresses causing a deterministic segfault at `0x0b404980`
during inference.

### Fix Options

1. **Proper flatbuffer schema support** (recommended):
   - Build `weight_cache_schema.fbs` with flatc during compile
   - Keep the original `Load()`/`LoadLastBuildStep()` code intact
   - This is what upstream expects; our schema removal was a workaround for
     missing flatc during cross-compilation

2. **Populate offset_to_addr_ from cache_key_to_offset_**:
   - After `Load()` succeeds and mmap is ready, iterate `cache_key_to_offset_`
     and insert `{loc.offset, mmap_handle.data() + loc.offset}` into `offset_to_addr_`
   - Problem: `cache_key_to_offset_` is only populated during build, not on reload

3. **Use in-memory weight cache** (simplest):
   - Force `kInMemoryCachePath` prefix so XNNPACK uses memfd instead of file-backed mmap
   - Avoids the Load() path entirely; cache is built and used in one session
   - Downside: no persistence across runs (cold start every time)

4. **Disable at XNNPACK level** (current approach):
   - Prevents the delegate from using any weight cache
   - Weights are packed fresh every invocation (slow cold start, ~10-30s on A53)

## Other Remaining Work

### Performance
- [ ] Re-enable weight cache (option 1 or 3 above) — eliminates cold-start penalty
- [ ] Profile actual inference to confirm NEON kernels are being selected by cpuinfo
- [ ] Consider `TFLITE_XNNPACK_DELEGATE_FLAG_DYNAMIC_FULLY_CONNECTED` tuning
- [ ] Test with `number_of_threads=4` explicitly (should be default via CpuConfig)

### Correctness
- [ ] Verify `E0000 engine_factory.h:234 Failed to register engine: ALREADY_EXISTS`
      is benign (appears to be — both prefill and decode engines registering same type)
- [ ] NPU warning is expected (no Google Tensor NPU on Broadcom)

### Build Hygiene
- [ ] The recipe's `do_compile:prepend` is 500+ lines of source patching via sed/python.
      Consider converting major patches to proper `.patch` files generated from a fork
- [ ] Pin flatbuffers version (currently `v25.9.23`) — if upstream changes API, build breaks
- [ ] The `do_compile[network] = "1"` is not ideal for reproducible builds;
      consider pre-fetching all FetchContent deps into SRC_URI tarballs

### Model Compatibility
- [ ] Test with other `.litertlm` models (Gemma 2B, etc.)
- [ ] The `kPrefilDecodeModelNameInTaskBundle` lowercase fix may not cover all models

## Hardware Reference

```
CPU: Broadcom Brahma-B53 (implementer 0x42, part 0x100)
Arch: ARMv8.0-A
Features: fp asimd evtstrm aes pmull sha1 sha2 crc32 cpuid
Cores: 4
Kernel: 4.19.294
```

Safe XNNPACK features: NEON (asimd), FP16 scalar, assembly
Unsafe: DOTPROD, FP16 vector, I8MM, BF16, SME, SME2
