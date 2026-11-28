#!/bin/bash
# Ant-cam mock: the real page (copy.json + home.html) plus the #ants section and an "ants" nav link.
# From live-site/:  bash _src/variants/ants/build.sh   ->  _variants/ants/index.html (not published)
set -euo pipefail
cd "$(dirname "$0")/../../.."
d=_src/variants/ants out=_variants/ants/index.html
python3 _src/render.py --home <(cat $d/section.html _src/home.html) --css $d/ants.css --root ../../ --out $out
perl -pi -e 's|^<a href="#everything">everything</a>$|<a href="#ants">ants</a>\n$&|' $out
grep -q 'href="#ants">ants<' $out || { echo "nav link not inserted" >&2; exit 1; }
