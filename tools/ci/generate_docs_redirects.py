#!/usr/bin/env python3
################################################################################
#  Licensed to the Apache Software Foundation (ASF) under one
#  or more contributor license agreements.  See the NOTICE file
#  distributed with this work for additional information
#  regarding copyright ownership.  The ASF licenses this file
#  to you under the Apache License, Version 2.0 (the
#  "License"); you may not use this file except in compliance
#  with the License.  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
# limitations under the License.
#################################################################################
"""Generate browser redirects for legacy versioned and stable Nightlies URLs."""

import os
from pathlib import Path
from urllib.parse import quote


def write_redirects(site: Path, name: str) -> None:
    old = f"/flink/{os.environ['LEGACY_PREFIX']}-{name}/"
    new = f"/flink/{os.environ['DOCS_PREFIX']}-{name}/"
    for page in site.rglob("*.html"):
        path = page.relative_to(site)
        target = new + quote(path.as_posix())
        if path.name == "index.html":
            target = target.removesuffix("index.html")
        redirect = Path("redirects") / name / path
        redirect.parent.mkdir(parents=True, exist_ok=True)
        redirect.write_text(f"""<!doctype html>
<meta charset="utf-8">
<title>Documentation moved</title>
<script>
  if (location.pathname.startsWith("{old}")) {{
    location.replace(location.href.replace("{old}", "{new}"));
  }}
</script>
<noscript><meta http-equiv="refresh" content="0; url={target}"></noscript>
<a href="{target}">Open documentation</a>
""")


if __name__ == "__main__":
    site = Path(os.environ["SITE_DIR"]) / "docs/target"
    branch = os.environ["flink_branch"]
    base = f"/flink/{os.environ['DOCS_PREFIX']}-{branch}/"
    if base not in (site / "index.html").read_text():
        raise SystemExit(f"Expected documentation under {base}")

    if branch.startswith("release-0."):
        write_redirects(site, branch)
    if os.environ.get("flink_alias") == "latest":
        write_redirects(site, "latest")
