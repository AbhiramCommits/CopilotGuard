import json

import pytest

from anthropic_bridge import RequestError, to_chat_request, to_message

SCHEMA = {"type": "object", "properties": {"line": {"type": ["integer", "null"]}}}


def request(schema=SCHEMA, choice="auto"):
    return {
        "system": "Be brief.",
        "max_tokens": 16000,
        "messages": [{"role": "user", "content": "hi"}],
        "tools": [{"name": "submit", "description": "Submit", "input_schema": schema}],
        "tool_choice": {"type": choice},
    }


def test_tool_becomes_a_json_schema_answer():
    chat = to_chat_request(request(), "model")
    assert chat["response_format"]["json_schema"] == {"name": "submit", "schema": SCHEMA}
    assert chat["messages"][0]["role"] == "system"
    assert chat["messages"][1] == {"role": "user", "content": "hi"}


def test_rejects_what_the_real_api_rejects():
    with pytest.raises(RequestError, match="not supported for this model"):
        to_chat_request(request(choice="tool"), "model")
    # The schema that this service sent until December 2026.
    old = {"type": "object", "properties": {"line": ["integer", "null"]}}
    with pytest.raises(RequestError, match="invalid JSON Schema"):
        to_chat_request(request(schema=old), "model")


def test_answer_becomes_a_tool_call():
    chat = {
        "choices": [{"finish_reason": "stop", "message": {"content": json.dumps({"line": 3})}}],
        "usage": {"prompt_tokens": 5, "completion_tokens": 2},
    }
    message = to_message(chat, "submit", "model")
    assert message["stop_reason"] == "tool_use"
    assert message["content"][0]["input"] == {"line": 3}
    assert message["usage"] == {"input_tokens": 5, "output_tokens": 2}


def test_cut_off_answer_is_not_a_tool_call():
    chat = {"choices": [{"finish_reason": "length", "message": {"content": '{"li'}}]}
    message = to_message(chat, "submit", "model")
    assert message["stop_reason"] == "max_tokens"
    assert message["content"] == []
