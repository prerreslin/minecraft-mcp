"""python measure.py [port]  The same map check the 1.2 way (separate calls, real waiting) and the 1.3 way
(batch, scene, skip, compare): calls, seconds, text characters, pictures. Needs a client with mcpbridge 1.3 in the Zhilec world."""
import base64, json, struct, sys, time, urllib.request

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 25597
CHAPTERS = ["debug/ch1", "debug/ch2", "debug/ch3"]
TICKS = 200  # datapack timers to wait for after a chapter start
YAWS = [0, 180]


def call(tool, args, stats=None):
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": tool, "arguments": args}}
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}/mcp", json.dumps(body).encode(), {"Content-Type": "application/json"})
    start = time.time()
    reply = json.load(urllib.request.urlopen(req, timeout=660))
    result = reply.get("result")
    if not result:
        sys.exit(f"{tool}: {reply}")
    if stats is None:
        stats = {"calls": 0, "chars": 0, "pictures": [], "errors": [], "compared": []}
    stats["calls"] += 1
    for item in result["content"]:
        if item["type"] == "text":
            stats["chars"] += len(item["text"])
            stats["compared"] += [l for l in item["text"].splitlines() if "% changed" in l or "NOT COMPARED" in l]
            if result.get("isError"):
                stats["errors"].append(f"{tool}: {item['text'][:300]}")
        else:  # width and height are in the PNG header
            stats["pictures"].append(struct.unpack(">II", base64.b64decode(item["data"])[16:24]))
    return stats


def start(chapter):
    return f"function zhilec:{chapter}"


def view(chapter, yaw):
    return f"measure_{chapter.replace('/', '_')}_{yaw}"


def save_views():
    for c in CHAPTERS:
        call("batch", {"steps": [{"cmd": start(c)}, {"tool": "skip", "args": {"ticks": TICKS}}]
                       + [{"tool": "look", "args": {"save": view(c, y), "yaw": y, "pitch": 0}} for y in YAWS]})


def old_way(stats):
    for c in CHAPTERS:
        call("run_command", {"command": start(c)}, stats)
        time.sleep(TICKS / 20)
        call("look", {"mode": "pano"}, stats)
        call("walk", {}, stats)
        for y in YAWS:
            call("look", {"yaw": y, "pitch": 0}, stats)


def new_way(stats):
    for c in CHAPTERS:
        call("batch", {"stop_on_error": False, "steps": [{"cmd": start(c)}, {"tool": "skip", "args": {"ticks": TICKS}}, {"tool": "scene"}]
                       + [{"tool": "look", "args": {"compare": view(c, y)}} for y in YAWS]}, stats)


save_views()  # once, the baseline for compare; not counted
rows = []
for name, way in (("old", old_way), ("new", new_way)):
    stats = {"calls": 0, "chars": 0, "pictures": [], "errors": [], "compared": []}
    begin = time.time()
    way(stats)
    rows.append((name, stats, time.time() - begin))
for name, s, seconds in rows:
    print(f"{name}: {s['calls']} calls, {seconds:.1f} s, {s['chars']} characters, {len(s['pictures'])} pictures "
          f"(~{sum(w * h for w, h in s['pictures']) // 750} tokens): {' '.join(f'{w}x{h}' for w, h in s['pictures'])}")
    for line in s["compared"]:
        print("  compare", line)
    for e in s["errors"]:
        print("  error", e)
