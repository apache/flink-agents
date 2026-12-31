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
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager

from typing_extensions import override


class AsyncThreadPool(ThreadPoolExecutor):
    """Thread pool whose shutdown releases framework-owned waits.

    Python cannot interrupt a running worker, so a worker that waits for an
    unbounded external condition registers its stop event. Shutdown signals
    every active wait before joining the workers.
    """

    def __init__(self, max_workers: int, thread_name_prefix: str) -> None:
        """Create the pool with an unset ``closing`` event."""
        super().__init__(max_workers=max_workers, thread_name_prefix=thread_name_prefix)
        self.closing = threading.Event()
        self._waits: set[threading.Event] = set()
        self._waits_lock = threading.Lock()

    @contextmanager
    def interrupt_on_shutdown(self, stop: threading.Event) -> Iterator[None]:
        """Wake this wait even if shutdown raced with worker startup."""
        with self._waits_lock:
            if self.closing.is_set():
                stop.set()
            self._waits.add(stop)
        try:
            yield
        finally:
            with self._waits_lock:
                self._waits.remove(stop)

    @override
    def shutdown(self, wait: bool = True, *, cancel_futures: bool = False) -> None:
        with self._waits_lock:
            self.closing.set()
            for stop in self._waits:
                stop.set()
        super().shutdown(wait=wait, cancel_futures=cancel_futures)
