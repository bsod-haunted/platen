#!/usr/bin/env bash
#
# URF oracle check — does Platen's UrfWriter still produce byte-identical Apple Raster output to
# the installed CUPS?
#
# "Oracle" in the testing sense: CUPS is the authoritative implementation of the URF format (Apple
# published nothing; CUPS's raster library is the de-facto spec), so instead of asserting what we
# believe the format looks like, we compare Platen's encoder against CUPS's:
#
#   1. The generator (testing/urf-oracle) writes two deterministic synthetic pages — 8 bpp grey and
#      24 bpp sRGB — twice each: once as URF through Platen's own UrfWriter, once as a CUPS raster
#      input file for the local CUPS.
#   2. `cupsfilter` converts the input to URF with the installed CUPS's rastertopwg filter.
#   3. The two URF files must be byte-identical. The one intended format difference — the page-count
#      block (Platen writes the true count, a streaming CUPS pipeline writes 0; ADR 0013) — is
#      neutralised by the generator setting the input's page-count field, so identity is exact.
#
# There is deliberately no round-trip step through a URF *reader* here: on a CUPS system the only
# URF consumer is libcupsfilters's pwgtoraster, whose geometry checks compare the input page size
# against the PPD's and fail identically on CUPS's own output for any mismatched page — that would
# test libcupsfilters and the PPD, not Platen's encoder. (Platen's writer→reader round-trip is
# covered by protocol/raster's unit tests instead.)
#
# Usage: scripts/urf-oracle-check.sh [workdir]
#
# The workdir (default: ${TMPDIR:-/tmp}/platen-urf-oracle) must not contain whitespace. Requires a
# JDK (scripts/env.sh / env.local.sh), the Gradle wrapper, and a CUPS installation providing
# `cupsfilter` and its rastertopwg filter.

set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

# shellcheck source=scripts/env.sh
. scripts/env.sh

work="${1:-${TMPDIR:-/tmp}/platen-urf-oracle}"
rm -rf -- "$work"
mkdir -p -- "$work"

fail() {
    echo "ORACLE CHECK FAILED: $1" >&2
    echo "artifacts kept in: $work" >&2
    exit 1
}

command -v cupsfilter >/dev/null 2>&1 || fail "cupsfilter not found — the oracle check needs a CUPS installation"

echo "==> Generating oracle pages with Platen's UrfWriter"
./gradlew --quiet :testing:urf-oracle:run --args="$work" || fail "generator failed to build/run"

for f in gray-platen.urf gray-input.raster rgb-platen.urf rgb-input.raster; do
    [ -s "$work/$f" ] || fail "generator did not produce $work/$f"
done

# Expected structure of every generated URF file (see UrfOracleGen.kt):
#   0..3   "UNIR" sync            4..7   "AST\0" page-count block magic
#   8..11  page count = 1         12      bits per pixel (08 grey / 18 rgb)
#   13      colour-space index (00 sgray / 01 srgb)
#   14      duplex byte = 1       24..27  width = 255      28..31 height = 512
#   32..35  resolution = 300
check_case() {
    local name="$1" bpp="$2" cs="$3"
    echo "==> Case '$name': CUPS raster input -> URF via local CUPS"

    cupsfilter -m image/urf -i application/vnd.cups-raster "$work/$name-input.raster" > "$work/$name-cups.urf" ||
        fail "cupsfilter could not convert $name-input.raster (is the CUPS installation complete?)"

    local hex
    hex="$(head -c 44 "$work/$name-platen.urf" | od -An -tx1 -v | tr -d ' \n')"
    [ "${#hex}" -ge 88 ] || fail "$name: Platen's URF file is shorter than its 44-byte file header"
    [ "${hex:0:8}" = "554e4952" ] || fail "$name: missing UNIR sync word"
    [ "${hex:8:8}" = "41535400" ] || fail "$name: missing AST page-count block magic"
    [ "${hex:16:8}" = "00000001" ] || fail "$name: page count is not 1"
    [ "${hex:24:2}" = "$bpp" ] || fail "$name: bits-per-pixel byte is not $bpp"
    [ "${hex:26:2}" = "$cs" ] || fail "$name: colour-space byte is not $cs"
    [ "${hex:28:2}" = "01" ] || fail "$name: duplex byte is not 1 (simplex)"
    [ "${hex:30:2}" = "00" ] || fail "$name: print-quality byte is not 0"
    [ "${hex:48:8}" = "000000ff" ] || fail "$name: page width is not 255"
    [ "${hex:56:8}" = "00000200" ] || fail "$name: page height is not 512"
    [ "${hex:64:8}" = "0000012c" ] || fail "$name: resolution is not 300 dpi"

    if cmp -s "$work/$name-platen.urf" "$work/$name-cups.urf"; then
        echo "    OK: Platen's URF is byte-identical to CUPS's ($(wc -c < "$work/$name-platen.urf") bytes)"
    else
        cmp "$work/$name-platen.urf" "$work/$name-cups.urf" || true
        fail "$name: Platen's output differs from CUPS's — investigate, then update the encoder or the expectations"
    fi
}

check_case gray 08 00
check_case rgb 18 01

echo "ORACLE CHECK PASSED"
echo "artifacts in: $work"