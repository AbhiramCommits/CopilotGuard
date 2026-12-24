#!/usr/bin/env python3
"""Serve the part of Anthropic's Messages API that CopilotGuard uses, from an open model.

It turns a request with one tool into an OpenAI-style chat request with a JSON schema, so the
service can run unchanged against vLLM:

    vllm serve Qwen/Qwen2.5-Coder-7B-Instruct --port 8000
    python anthropic_bridge.py --upstream http://127.0.0.1:8000 --port 8099
    ANTHROPIC_BASE_URL=http://127.0.0.1:8099 ANTHROPIC_API_KEY=unused java -jar app.jar

Like the real API, it answers 400 to a tool schema that is not valid JSON Schema and to a forced
tool. --fail-rate makes it answer 429 to that share of requests, to test the retries.
"""
import argparse
import json
import random
import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from jsonschema import Draft202012Validator, SchemaError


class RequestError(Exception):
    pass


def to_chat_request(body, model, seed=0):
    """Translate one Messages request. Raises RequestError where the real API answers 400."""
    tools = body.get("tools") or []
    if len(tools) != 1:
        raise RequestError("exactly one tool is supported")
    if (body.get("tool_choice") or {}).get("type") in ("tool", "any"):
        raise RequestError('tool_choice: type "tool" and "any" are not supported for this model.')
    tool = tools[0]
    schema = tool["input_schema"]
    try:
        Draft202012Validator.check_schema(schema)
    except SchemaError as exc:
        raise RequestError(f"tools.0.input_schema: invalid JSON Schema: {exc.message}") from exc
    system = (
        f"{body.get('system', '')}\nThe tool \"{tool['name']}\" ({tool.get('description', '')}) "
        "is called by answering with its JSON arguments and nothing else."
    )
    return {
        "model": model,
        "messages": [{"role": "system", "content": system}, *body["messages"]],
        "max_tokens": min(body.get("max_tokens", 4096), 4096),
        "temperature": 0.0,
        "seed": seed,
        "response_format": {
            "type": "json_schema",
            "json_schema": {"name": tool["name"], "schema": schema},
        },
    }


def to_message(chat, tool_name, model):
    """Translate the chat answer back into a Messages response."""
    choice = chat["choices"][0]
    usage = chat.get("usage", {})
    content = []
    stop_reason = "max_tokens"
    if choice.get("finish_reason") != "length":
        stop_reason = "tool_use"
        content = [{
            "type": "tool_use",
            "id": "toolu_bridge",
            "name": tool_name,
            "input": json.loads(choice["message"]["content"]),
        }]
    return {
        "id": chat.get("id", "msg_bridge"),
        "type": "message",
        "role": "assistant",
        "model": model,
        "stop_reason": stop_reason,
        "content": content,
        "usage": {
            "input_tokens": usage.get("prompt_tokens", 0),
            "output_tokens": usage.get("completion_tokens", 0),
        },
    }


def make_handler(args):
    rng = random.Random(0)
    lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def reply(self, status, payload, headers=()):
            data = json.dumps(payload).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            for name, value in headers:
                self.send_header(name, value)
            self.end_headers()
            self.wfile.write(data)

        def error(self, status, kind, message, headers=()):
            self.reply(
                status, {"type": "error", "error": {"type": kind, "message": message}}, headers
            )

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
            with lock:
                limited = rng.random() < args.fail_rate
            if limited:
                self.error(429, "rate_limit_error", "simulated", [("Retry-After", "1")])
                return
            try:
                chat_request = to_chat_request(body, args.model)
            except RequestError as exc:
                self.error(400, "invalid_request_error", str(exc))
                return
            request = urllib.request.Request(
                f"{args.upstream}/v1/chat/completions",
                json.dumps(chat_request).encode(),
                {"Content-Type": "application/json"},
            )
            try:
                with urllib.request.urlopen(request, timeout=300) as response:
                    chat = json.load(response)
            except urllib.error.HTTPError as exc:
                self.error(exc.code, "api_error", exc.read().decode()[:500])
                return
            except OSError as exc:
                self.error(529, "overloaded_error", str(exc))
                return
            self.reply(200, to_message(chat, body["tools"][0]["name"], args.model))

        def log_message(self, *_):
            pass

    return Handler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream", default="http://127.0.0.1:8000")
    parser.add_argument("--model", default="Qwen/Qwen2.5-Coder-7B-Instruct")
    parser.add_argument("--port", type=int, default=8099)
    parser.add_argument("--fail-rate", type=float, default=0.0)
    args = parser.parse_args()
    print(f"bridge on 127.0.0.1:{args.port} -> {args.upstream} ({args.model})", flush=True)
    ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(args)).serve_forever()


if __name__ == "__main__":
    main()
