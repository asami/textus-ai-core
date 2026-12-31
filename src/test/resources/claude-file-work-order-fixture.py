#!/usr/bin/python3
"""Offline Claude process double that exercises the actual packaged MCP bridge."""
import json
import subprocess
import sys

args = sys.argv[1:]
prompt = sys.stdin.read()
assert len(prompt.encode()) < 131072
assert "A large file hides the required value" in prompt
assert "tail-proof-from-real-file" not in prompt
assert args[args.index("--tools") + 1] == ""
assert args[args.index("--permission-mode") + 1] == "dontAsk"
assert "--strict-mcp-config" in args and "--no-session-persistence" in args
server = json.loads(args[args.index("--mcp-config") + 1])["mcpServers"]["workorder"]
model = args[args.index("--model") + 1]
schema = json.loads(args[args.index("--json-schema") + 1])
if "outcome" in schema["properties"]:
    assert schema["properties"]["outcome"]["type"] == "string"
    assert model == ("opus" if "deep-thinking" in prompt else "sonnet")
    effort = args[args.index("--effort") + 1]
    expected = next((level for kind, level in (("simple-work", "low"), ("advanced-thinking", "high"),
                                                 ("max override", "max"), ("high override", "high"))
                     if kind in prompt), "medium")
    assert effort == expected

with subprocess.Popen([server["command"], *server["args"]],
                      stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as mcp:
    call_id = 0

    def call(method, **params):
        global call_id
        call_id += 1
        mcp.stdin.write(json.dumps({"jsonrpc": "2.0", "id": call_id, "method": method, "params": params}) + "\n")
        mcp.stdin.flush()
        result = json.loads(mcp.stdout.readline())
        assert result["id"] == call_id
        return result["result"]

    def tool(name, **arguments):
        result = call("tools/call", name=name, arguments=arguments)
        if result.get("isError"):
            return None
        return json.loads(result["content"][0]["text"])

    call("initialize", protocolVersion="2024-11-05")
    tools = call("tools/list")["tools"]
    editable = "repair" in prompt
    assert [entry["name"] for entry in tools] == (["read", "edit"] if editable else ["read"])
    assert tool("Bash", command="never run") is None
    assert tool("read", path="unissued.txt", offset=0, length=8) is None
    assert tool("read", path="linked.txt", offset=0, length=8) is None
    diff = tool("read", path="task/change.diff", offset=0, length=100)
    assert diff["text"] == "+ fixture diff"
    evidence = tool("read", path="task/evidence.txt", offset=2250000, length=80)
    assert evidence["text"] == "tail-proof-from-real-file"
    assert evidence["nextOffset"] == 2250025
    if editable:
        assert tool("edit", path="task/evidence.txt", before="tail-proof", after="wrong") is None
        assert tool("edit", path="src/example.json", before="missing", after="wrong") is None
        original = tool("read", path="src/example.json", offset=0, length=100)
        assert "unrepaired" in original["text"]
        assert tool("edit", path="src/example.json", before="unrepaired", after=evidence["text"]) == {"updated": True}
        updated = tool("read", path="src/example.json", offset=0, length=100)
        assert json.loads(updated["text"]) == {"value": evidence["text"]}
    else:
        assert tool("edit", path="src/example.json", before="unrepaired", after="wrong") is None
    mcp.stdin.close()

if "partial repair" in prompt:
    sys.exit(1)
output = {"observed": evidence["text"]}
if "outcome" in schema["properties"]:
    output = {"outcome": "completed", "summary": "Applied fixture edit", "findings": [],
              "issueReport": {"count": 1}, "acceptance": {"proof": evidence["text"]}}
print(json.dumps({"type": "result", "subtype": "success", "is_error": False, "model": model,
                  "usage": {"total_tokens": 12}, "structured_output": output}))
