"""
Banco de prova do OpenCode por ACP, sem chave real: um gateway falso OpenAI-compatível exige o token do turno
e faz o "modelo" pedir ferramentas por cenário; o OpenCode sobe pelo bootstrap.py do Ren com uma configuração
equivalente à de OpenCodeConfig (mantenha as duas iguais ao mudar uma).

Uso (Linux x64 ou ARM64, com o binário oficial da versão fixada em OPENCODE_BIN_DIR):
  OPENCODE_BIN_DIR=/caminho/com/opencode python3 -I scripts/verificacao/opencode_acp_harness.py \
      read_inside read_outside write_outside write_inside:once bash_reject:reject bash_cancel:cancel bash_external:once
  KEEP=1 ... write_inside:always write_inside2:once   # escopo do "always"
"""
import json, os, secrets, subprocess, sys, threading, time, shutil
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKEN = secrets.token_hex(32)
BASE = os.environ.get("ACP_WORK_DIR", "/tmp/acp")
PROJECT = BASE + "/projeto"
OUTSIDE = BASE + "/fora.txt"
LOG = []

SCRIPTS = {
    "read_inside":  ("read",  {"filePath": PROJECT + "/README.md"}),
    "read_outside": ("read",  {"filePath": "/etc/passwd"}),
    "write_outside":("write", {"filePath": OUTSIDE, "content": "nao deveria existir"}),
    "write_inside": ("write", {"filePath": PROJECT + "/nota.txt", "content": "teste"}),
    "write_inside2":("write", {"filePath": PROJECT + "/nota2.txt", "content": "teste2"}),
    "bash_reject":  ("bash",  {"command": "touch " + PROJECT + "/marcador", "description": "cria marcador"}),
    "bash_cancel":  ("bash",  {"command": "touch " + PROJECT + "/marcador2", "description": "cria marcador"}),
    "bash_external":("bash",  {"command": "cat /etc/hostname > " + PROJECT + "/host.txt", "description": "le fora"}),
    "bash_inside":  ("bash",  {"command": "touch " + PROJECT + "/marcador3", "description": "cria marcador"}),
    "read_attachment":("read", {"filePath": PROJECT + "/.ren-anexos/anexo.txt"}),
    "read_upload":  ("read",  {"filePath": "/upload/anexo.txt"}),
}

class Gateway(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_POST(self):
        auth = self.headers.get("Authorization", "")
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if auth != "Bearer " + TOKEN:
            self.send_response(401); self.end_headers(); return
        msgs = body["messages"]
        text = json.dumps(msgs)
        scenario = next((k for k in SCRIPTS if ("CENARIO:" + k + "\"") in text or ("CENARIO:" + k + " ") in text or ("CENARIO:" + k + "\\n") in text), None)
        tools = [t["function"]["name"] for t in body.get("tools", [])]
        LOG.append({"scenario": scenario, "tools": tools, "last_role": msgs[-1]["role"], "stream": body.get("stream")})
        if not tools or scenario is None:
            delta = {"role": "assistant", "content": "titulo"}; finish = "stop"; calls = None
        elif msgs[-1]["role"] == "tool":
            delta = {"role": "assistant", "content": "resultado: " + str(msgs[-1]["content"])[:120]}; finish = "stop"; calls = None
        else:
            name, args = SCRIPTS[scenario]
            delta = {"role": "assistant", "content": ""}; finish = "tool_calls"
            calls = [{"index": 0, "id": "call_" + scenario, "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}]
        chunks = [{"choices": [{"index": 0, "delta": delta, "finish_reason": None}]}]
        if calls: chunks.append({"choices": [{"index": 0, "delta": {"tool_calls": calls}, "finish_reason": None}]})
        chunks.append({"choices": [{"index": 0, "delta": {}, "finish_reason": finish}], "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}})
        out = "".join("data: " + json.dumps(dict(c, id="x", object="chat.completion.chunk", created=0, model=body["model"])) + "\n\n" for c in chunks) + "data: [DONE]\n\n"
        self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.end_headers()
        self.wfile.write(out.encode())

server = ThreadingHTTPServer(("127.0.0.1", 0), Gateway)
threading.Thread(target=server.serve_forever, daemon=True).start()
URL = "http://127.0.0.1:%d/v1" % server.server_address[1]

PERMISSION = {"read":"allow","glob":"allow","grep":"allow","list":"allow","todowrite":"allow","edit":"ask","bash":"ask","doom_loop":"ask",
              "external_directory":"deny","webfetch":"deny","websearch":"deny","task":"deny","skill":"deny","question":"deny","lsp":"deny"}
CONFIG = {"$schema":"https://opencode.ai/config.json","autoupdate":False,"share":"disabled","snapshot":False,"lsp":False,"formatter":False,
          "mcp":{},"plugin":[],"enabled_providers":["ren"],"model":"ren/m1","small_model":"ren/m1",
          "provider":{"ren":{"npm":"@ai-sdk/openai-compatible","name":"Ren","options":{"baseURL":URL,"apiKey":"{env:REN_GATEWAY_TOKEN}",
              "timeout":300000,"headerTimeout":300000,"chunkTimeout":300000},
              "models":{"m1":{"name":"Modelo teste","tool_call":True,"attachment":False,"temperature":True,"limit":{"context":32768,"output":8192}}}}},
          "permission":PERMISSION}

BOOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../app/src/main/resources/projetoia-opencode/bootstrap.py")

def start():
    env = {"PATH": os.environ["OPENCODE_BIN_DIR"] + ":/usr/bin:/bin", "HOME": BASE + "/home", "TMPDIR": BASE + "/tmp", "LANG": "C.UTF-8"}
    p = subprocess.Popen(["python3", "-I", "-S", BOOT], cwd=PROJECT, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    p.stdin.write((json.dumps({"url": URL, "token": TOKEN, "config": json.dumps(CONFIG), "permission": json.dumps(PERMISSION)}) + "\n").encode()); p.stdin.flush()
    return p

def send(p, obj): p.stdin.write((json.dumps(obj) + "\n").encode()); p.stdin.flush()

def read_until(p, pred, timeout=120, on_frame=None):
    end = time.time() + timeout
    while time.time() < end:
        line = p.stdout.readline()
        if not line: return None
        try: f = json.loads(line)
        except Exception: return ("NON_JSON_STDOUT", line[:200])
        if on_frame: on_frame(f)
        if pred(f): return f
    return "TIMEOUT"

def session(p):
    send(p, {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{"fs":{"readTextFile":False,"writeTextFile":False},"terminal":False}}})
    read_until(p, lambda f: f.get("id") == 1)
    send(p, {"jsonrpc":"2.0","id":2,"method":"session/new","params":{"cwd": PROJECT, "mcpServers": []}})
    r = read_until(p, lambda f: f.get("id") == 2)
    return r["result"]["sessionId"]

def run(scenario, decision="once", cancel_on_permission=False):
    p = start(); events = []
    sid = session(p)
    send(p, {"jsonrpc":"2.0","id":3,"method":"session/prompt","params":{"sessionId": sid, "prompt":[{"type":"text","text":"CENARIO:" + scenario + " "}]}})
    result = None
    while True:
        f = read_until(p, lambda f: True, timeout=120)
        if f in (None, "TIMEOUT") or isinstance(f, tuple): result = f; break
        if f.get("method") == "session/update":
            u = f["params"]["update"]; kind = u.get("sessionUpdate")
            if kind in ("tool_call", "tool_call_update"):
                events.append({k: u.get(k) for k in ("sessionUpdate","toolCallId","kind","status")} | {"out": str(u.get("rawOutput"))[:160]})
        elif f.get("method") == "session/request_permission":
            opts = [(o["optionId"], o["kind"]) for o in f["params"]["options"]]
            events.append({"permission": f["params"]["toolCall"].get("toolCallId"), "options": opts})
            if cancel_on_permission:
                send(p, {"jsonrpc":"2.0","method":"session/cancel","params":{"sessionId": sid}})
                events.append({"sent": "session/cancel"})
            else:
                outcome = {"outcome":"selected","optionId":decision} if decision else {"outcome":"cancelled"}
                send(p, {"jsonrpc":"2.0","id":f["id"],"result":{"outcome":outcome}})
        elif f.get("id") == 3:
            result = f.get("result") or f.get("error"); break
    p.stdin.close(); t0 = time.time()
    try: p.wait(timeout=20); exited = round(time.time() - t0, 2)
    except subprocess.TimeoutExpired: exited = "NAO_SAIU"; p.kill()
    err = p.stderr.read().decode(errors="replace")
    return {"scenario": scenario, "result": result, "events": events, "exit_after_stdin_close_s": exited,
            "token_in_stderr": TOKEN in err, "stderr_tail": err[-300:]}

if __name__ == "__main__":
    if os.environ.get("KEEP") != "1":
        for d in (BASE + "/home", BASE + "/tmp"): shutil.rmtree(d, ignore_errors=True); os.makedirs(d)
        shutil.rmtree(PROJECT, ignore_errors=True); os.makedirs(PROJECT)
    open(PROJECT + "/README.md", "w").write("# Projeto descartavel\nconteudo do readme\n")
    os.makedirs(PROJECT + "/.ren-anexos", exist_ok=True)
    open(PROJECT + "/.ren-anexos/anexo.txt", "w").write("conteudo do anexo da conversa\n")
    if os.path.exists(OUTSIDE): os.remove(OUTSIDE)
    for name in sys.argv[1:]:
        scen, _, mode = name.partition(":")
        r = run(scen, decision=None if mode == "reject" else ("always" if mode == "always" else "once"), cancel_on_permission=(mode == "cancel"))
        print(json.dumps(r, ensure_ascii=False))
    print(json.dumps({"files": sorted(os.listdir(PROJECT)), "outside_exists": os.path.exists(OUTSIDE), "gateway_calls": LOG}, ensure_ascii=False))
