"""python mc.py [port] tool '{json}'|file.json|- [out.png]  Calls one bridge tool, prints the text, saves the pictures."""
import base64, json, os, sys, urllib.request

args = sys.argv[1:]
port = int(args.pop(0)) if args and args[0].isdigit() else 25599
raw = args[1] if len(args) > 1 else "{}"
if raw == "-":
    raw = sys.stdin.buffer.read().decode("utf-8-sig")
elif os.path.isfile(raw):
    with open(raw, encoding="utf-8-sig") as f:
        raw = f.read()
arguments = json.loads(raw)
if isinstance(arguments, list):  # batch steps
    arguments = {"steps": arguments}
body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": args[0], "arguments": arguments}}
req = urllib.request.Request(f"http://127.0.0.1:{port}/mcp", json.dumps(body).encode(), {"Content-Type": "application/json"})
reply = json.load(urllib.request.urlopen(req, timeout=660))
result = reply.get("result")
if not result:
    sys.exit(str(reply))
saved = 0
for item in result["content"]:
    if item["type"] == "text":
        sys.stdout.buffer.write((item["text"] + "\n").encode())
    else:
        name, ext = os.path.splitext(args[2] if len(args) > 2 else "out.png")
        saved += 1
        out = name + (f"-{saved}" if saved > 1 else "") + ext
        with open(out, "wb") as f:
            f.write(base64.b64decode(item["data"]))
        print("saved", out)
sys.exit(1 if result.get("isError") else 0)
