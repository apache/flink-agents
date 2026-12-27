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
################################################################################
"""Worker pool that runs the asynchronous code of Python actions."""

import threading
from concurrent.futures import ThreadPoolExecutor

from typing_extensions import override


class AsyncThreadPool(ThreadPoolExecutor):
    """Thread pool whose shutdown releases framework-owned waits.

    Python cannot interrupt a running worker, so a worker that waits for an
    unbounded external condition watches ``closing`` instead of sleeping. Shutdown
    sets it before waiting for running work, like ``shutdownNow`` interrupting the
    workers of the Java async pool.
    """

    def __init__(self, max_workers: int, thread_name_prefix: str) -> None:
        """Create the pool with an unset ``closing`` event."""
        super().__init__(max_workers=max_workers, thread_name_prefix=thread_name_prefix)
        self.closing = threading.Event()

    @override
    def shutdown(self, wait: bool = True, *, cancel_futures: bool = False) -> None:
        self.closing.set()
        super().shutdown(wait=wait, cancel_futures=cancel_futures)
