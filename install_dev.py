"""Stage a dev ZIP through the running IDE's native installer; never restart it."""

import argparse
import itertools
import json
import urllib.request
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--project", required=True, type=Path)
    parser.add_argument("--ide-home", required=True, type=Path)
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    sequence = itertools.count(1)
    headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}

    def rpc(method, params):
        request = urllib.request.Request(args.url, json.dumps({
            "jsonrpc": "2.0", "id": next(sequence), "method": method, "params": params,
        }).encode(), headers)
        with urllib.request.urlopen(request, timeout=300) as response:
            if method == "initialize":
                headers["Mcp-Session-Id"] = response.headers["Mcp-Session-Id"]
            reply = json.load(response)
        if "error" in reply:
            raise RuntimeError(reply["error"])
        return reply["result"]

    rpc("initialize", {"protocolVersion": "2025-03-26", "capabilities": {},
                       "clientInfo": {"name": "worktree-install-dev", "version": "1"}})
    stream = urllib.request.Request(args.url, headers={
        "Accept": "text/event-stream", "Mcp-Session-Id": headers["Mcp-Session-Id"],
    })
    with urllib.request.urlopen(stream, timeout=300):
        tools = rpc("tools/list", {})
        if not any(tool["name"] == "worktree_install_plugin" for tool in tools["tools"]):
            raise SystemExit("Bootstrap required: install this ZIP via Settings > Plugins > "
                             "Install Plugin from Disk, then restart the IDE separately.")
        response = rpc("tools/call", {
            "name": "worktree_install_plugin",
            "arguments": {
                "projectPath": str(args.project.resolve(strict=True)),
                "directory": str(args.project.resolve(strict=True)),
                "archive": str(args.archive.resolve(strict=True)),
                "ideHome": str(args.ide_home.resolve(strict=True)),
            },
        })
        if response.get("isError"):
            raise RuntimeError(response)
        result = json.loads(response["content"][0]["text"])
        if result.get("status") != "staged":
            raise RuntimeError(result)
        print(json.dumps(result, indent=2))
        print("Update staged. Restart separately via the IDE or MCP RestartIde action.")


if __name__ == "__main__":
    main()
