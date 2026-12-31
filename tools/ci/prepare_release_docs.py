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
"""Build release docs with the version list from the publishing branch."""

import os
import re
from pathlib import Path


# Keep each release's own version, content and settings. Only the list shared by
# the version picker and All Versions should follow the publishing branch.
VERSION_LIST = re.compile(r"^  PreviousDocs = \[.*?^  \]", re.MULTILINE | re.DOTALL)


def prepare_release_docs() -> None:
    versions = VERSION_LIST.search(Path("docs/config.toml").read_text())
    if not versions:
        raise ValueError("Missing PreviousDocs in the publishing configuration")

    docs = Path(os.environ["SITE_DIR"]) / "docs"
    config = docs / "config.toml"
    text, count = VERSION_LIST.subn(versions.group(), config.read_text())
    if count != 1:
        raise ValueError("Expected one PreviousDocs list in the release configuration")
    old, new = os.environ["LEGACY_PREFIX"], os.environ["DOCS_PREFIX"]
    config.write_text(text.replace(f"{old}-release-", f"{new}-release-"))

    banner = docs / "layouts/partials/docs/inject/content-before.html"
    banner.write_text(banner.read_text().replace(f"{old}-latest", f"{new}-latest"))


if __name__ == "__main__":
    prepare_release_docs()
