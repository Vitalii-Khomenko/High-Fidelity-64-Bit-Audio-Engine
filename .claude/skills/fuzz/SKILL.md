---
name: fuzz
description: Fuzz the audio file parsers and the USB descriptor parser with libFuzzer, triage crashes and hangs, and turn them into regression inputs. Use after decoder, tag, CUE or USB parser changes, or when asked to look for crashes.
---

# Fuzzing

```bash
nice -n 10 bash tests/fuzz/run.sh 600     # seconds; uses 7 threads
```

- `tests/fuzz/fuzz_file.cpp`: one input, every reader. It sniffs the format, opens it with `openDecoder` in a CUE range, reads, seeks (middle, last frame, past the end, back to 0), and reads tags with covers, ReplayGain and the duration probe.
- `tests/fuzz/fuzz_uac.cpp`: `parseUac` on USB descriptors.
- Everything is built in `tests/fuzz/.cache` (gitignored). Third-party code uses ASan only (libogg's harmless signed shifts would stop UBSan). Our code uses ASan and UBSan with `-fwrapv`, as the Android build does.
- Findings land in `tests/fuzz/.cache/crashes/` (`crash-*`, `timeout-*`, `oom-*`, `slow-unit-*`).

## Triage

1. Reproduce: `tests/fuzz/.cache/fuzz_file -timeout=10 <file>`. A crash prints the stack.
2. A hang prints no stack. Run it under gdb and interrupt it (`gdb -batch -ex run -ex bt --args ... ` with `timeout -s INT`), or use `perf top -p`.
3. Fix the cause, not the symptom. In vendored code, mark the change with `HiFi Player:` and record it (`src/third_party/libtta/CHANGES` etc.).
4. Copy the input to `tests/fuzz/regressions/file/<sha1-prefix>`. `tests/native/run.sh` replays every regression input with ASan and UBSan, and fails on a crash or on a run over 5 s.
5. Run `bash tests/native/run.sh`, and on the phone open the file and seek in it (see the device-test skill).

Fixed so far: dr_flac seek UB, NULL reads and LPC overflow; libtta's out-of-bounds rice tables; dr_wav skipping a 2^64-byte chunk in 2 GiB steps (FileSource now refuses seeks past the end).
