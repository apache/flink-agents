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
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Barrier, Event, Thread
from typing import Iterator

from pydantic import BaseModel


def serve_endpoint() -> Iterator[tuple[str, list[dict]]]:
    requests = []
    done = Event()
    overlap = Barrier(2, timeout=5)

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            requests.append(request)
            if self.path.startswith("/parallel/"):
                overlap.wait()
            if self.path.startswith("/timeout/"):
                done.wait(timeout=5)
                return
            if self.path.startswith("/fail/") or (
                self.path.startswith("/retry/") and len(requests) == 1
            ):
                self.send_response(429)
                self.send_header("Content-Type", "application/json")
                self.send_header("Retry-After", "0")
                self.end_headers()
                self.wfile.write(
                    b'{"error":{"message":"busy","code":"rate_limit_exceeded"}}'
                )
                return
            message = {"role": "assistant", "content": "Paris"}
            finish = "stop"
            if request.get("tools") and request["messages"][-1]["role"] != "tool":
                message = {
                    "role": "assistant",
                    "content": None,
                    "tool_calls": [
                        {
                            "id": "call-1",
                            "type": "function",
                            "function": {
                                "name": "capital",
                                "arguments": '{"country":"France"}',
                            },
                        }
                    ],
                }
                finish = "tool_calls"
            if request.get("response_format"):
                message["content"] = '{"city":"Paris"}'
            if self.path.startswith("/audio/"):
                message = {
                    "role": "assistant",
                    "content": None,
                    "audio": {
                        "id": "audio-1",
                        "data": "aGVsbG8=",
                        "expires_at": 4102444800,
                        "transcript": "Paris",
                    },
                }
            data = {
                "id": "chatcmpl-test",
                "object": "chat.completion",
                "created": 1,
                "model": "backend-model",
                "choices": [
                    {
                        "index": 0,
                        "message": message,
                        "finish_reason": finish,
                    }
                ],
                "usage": {
                    "prompt_tokens": 7,
                    "completion_tokens": 1,
                    "total_tokens": 8,
                },
            }
            if self.path.startswith("/missing/"):
                del data["usage"]
            elif self.path.startswith("/empty/"):
                data["usage"].update(completion_tokens=0, total_tokens=7)
            payload = json.dumps(data).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05})
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}/v1", requests
        finally:
            done.set()
            server.shutdown()
            thread.join()


def deployment(url, group, model, route="ok") -> dict:
    return {
        "model_name": group,
        "litellm_params": {
            "model": f"openai/{model}",
            "api_base": f"{url.removesuffix('/v1')}/{route}/v1",
            "api_key": "fake",
            "max_retries": 0,
        },
    }


class Capital(BaseModel):
    city: str
