#!/usr/bin/env bash
# Coverage-guided fuzzing of the file parsers and the USB descriptor parser
# (libFuzzer + ASan; UBSan on our own code). Needs clang with libFuzzer.
#   bash tests/fuzz/run.sh [seconds]     default 600
# Uses 7 of the machine's threads (6 for files, 1 for USB descriptors).
# Third-party decoders are instrumented too (ASan only: libogg's signed shifts
# are known and harmless). Findings land in tests/fuzz/.cache/crashes; once
# fixed, copy them to tests/fuzz/regressions/file so tests/native/run.sh
# replays them.
set -euo pipefail
cd "$(dirname "$0")/../.."
seconds=${1:-600}
root=$PWD
tp=$root/src/third_party
cache=tests/fuzz/.cache
mkdir -p "$cache/obj" "$cache/corpus" "$cache/uac_corpus" "$cache/crashes"
command -v clang++ >/dev/null || { echo "clang++ with libFuzzer is required" >&2; exit 1; }

# ── Instrumented third-party decoders (cached; rebuilt when a source changes) ──
san_tp="-O1 -g -w -fsanitize=fuzzer-no-link,address -fno-omit-frame-pointer"
inc_tp="-I$tp/ogg/include -I$tp/opus/include -I$tp/opus -I$tp/opus/celt -I$tp/opus/silk -I$tp/opus/silk/float
        -I$tp/opusfile/include -I$tp/wavpack/include -I$tp/monkeys-audio/Shared -I$tp/monkeys-audio/MACLib -I$tp/libtta"
def_tp="-DOPUS_BUILD -DUSE_ALLOCA -DHAVE_LRINT -DHAVE_LRINTF -DENABLE_HARDENING -DOP_DISABLE_HTTP -DOP_DISABLE_DOCS"
{
    ls $tp/ogg/src/{bitwise,framing}.c
    for f in analysis bitrate block codebook envelope floor0 floor1 info lpc lsp mapping0 mdct psy registry res0 \
             sharedbook smallft synthesis window vorbisfile; do echo $tp/vorbis/lib/$f.c; done
    ls $tp/opus/celt/*.c $tp/opus/silk/*.c $tp/opus/silk/float/*.c $tp/opus/src/*.c | grep -v opus_multistream_encoder
    ls $tp/opusfile/src/{info,internal,opusfile,stream}.c $tp/wavpack/src/*.c
    ls $tp/monkeys-audio/MACLib/*.cpp $tp/monkeys-audio/MACLib/Old/*.cpp $tp/monkeys-audio/Shared/*.cpp
    echo $tp/libtta/libtta.cpp
} > "$cache/sources.txt"
export san_tp inc_tp def_tp tp cache
xargs -P 7 -I{} bash -c '
    src="{}"; obj="$cache/obj/$(echo "$src" | md5sum | cut -c1-16).o"
    [[ -f "$obj" && ! "$src" -nt "$obj" ]] && exit 0
    extra=""
    case "$src" in *AVX2*) extra=-mavx2;; *AVX512*) extra="-mavx512dq -mavx512bw";; *SSE4.1*) extra=-msse4.1;; esac
    case "$src" in
        *vorbis/lib*) clang $san_tp -I$tp/ogg/include -I$tp/vorbis/include -I$tp/vorbis/lib -c "$src" -o "$obj";;
        *libtta.cpp)  clang++ -std=c++14 $san_tp $inc_tp $def_tp -c "$src" -o "$obj";;
        *.cpp)        clang++ -std=c++17 $san_tp $inc_tp $def_tp $extra -c "$src" -o "$obj";;
        *)            clang $san_tp $inc_tp $def_tp -c "$src" -o "$obj";;
    esac' < "$cache/sources.txt"
rm -f "$cache/libtp.a"
ar rcs "$cache/libtp.a" $(while read -r s; do echo "$cache/obj/$(echo "$s" | md5sum | cut -c1-16).o"; done < "$cache/sources.txt")

# ── Targets ──────────────────────────────────────────────────────────────────
# -fwrapv as in the Android build (CMakeLists.txt).
san="-O1 -g -fwrapv -fsanitize=fuzzer,address,undefined -fno-sanitize-recover=undefined -fno-omit-frame-pointer"
inc="-Isrc -Itests/native/stubs -I$tp/ogg/include -I$tp/vorbis/include -I$tp/opus/include -I$tp/opusfile/include
     -I$tp/wavpack/include -I$tp/monkeys-audio/Shared -I$tp/monkeys-audio/MACLib -I$tp/libtta"
clang++ -std=c++17 $san $inc tests/fuzz/fuzz_file.cpp "$cache/libtp.a" -lm -o "$cache/fuzz_file"
clang++ -std=c++17 $san -Isrc tests/fuzz/fuzz_uac.cpp -o "$cache/fuzz_uac"

# ── Seed corpus: small real files in every format the tools here can write ──
if [[ -z "$(ls -A "$cache/corpus")" ]]; then
    c=$cache/corpus
    sox -n -r 44100 -c 2 -b 16 "$c/a16.wav" synth 0.05 sine 440 vol 0.3
    sox -n -r 96000 -c 1 -b 24 "$c/a24.wav" synth 0.03 sine 440
    sox -n -r 48000 -c 2 -e floating-point -b 32 "$c/af.wav" synth 0.03 sine 440
    sox -n -r 44100 -c 2 -b 24 "$c/a.aiff" synth 0.03 sine 440
    sox -n -r 44100 -c 6 -b 16 "$c/a6.wav" synth 0.02 sine 440
    flac -s --tag=TITLE=T --tag="REPLAYGAIN_TRACK_GAIN=-3 dB" "$c/a16.wav" -o "$c/a.flac"
    lame --silent --tt Title --ta Artist -b 128 "$c/a16.wav" "$c/a.mp3"
    sox "$c/a16.wav" --comment "TITLE=x" "$c/a.ogg"
    command -v wavpack >/dev/null && wavpack -q "$c/a16.wav" -o "$c/a.wv"
    if command -v ffmpeg >/dev/null; then
        ffmpeg -loglevel error -i "$c/a16.wav" -c:a tta "$c/a.tta"
        ffmpeg -loglevel error -i "$c/a16.wav" -c:a libopus "$c/a.opus"
        ffmpeg -loglevel error -i "$c/a16.wav" -c:a aac "$c/a.m4a"
    fi
    cp tests/fuzz/regressions/file/* "$c/"
fi

# ── Run ──────────────────────────────────────────────────────────────────────
ulimit -c 0
common="-max_total_time=$seconds -rss_limit_mb=2048 -malloc_limit_mb=1024 -timeout=10"
"$cache/fuzz_uac" "$cache/uac_corpus" $common -artifact_prefix="$cache/crashes/uac-" > "$cache/uac.log" 2>&1 &
uac=$!
# Six independent fuzzing processes sharing the corpus (logs: fuzz-N.log). Each
# stops at its first finding. (libFuzzer's -fork mode crashes in its parent here.)
(cd "$cache" && rm -f fuzz-*.log && ./fuzz_file corpus -jobs=6 -workers=6 -max_len=65536 \
     $common -artifact_prefix=crashes/ > file.log 2>&1) || true
wait $uac || true
found=$(ls "$cache/crashes" | wc -l)
echo "Fuzzing done ($seconds s): $found finding(s) in $cache/crashes"
[[ $found -eq 0 ]]
