import json
import os
import tempfile

# Read exactly the first line. Buffered read-ahead would swallow ACP frames that
# OpenCode must read from the same stdin after exec.
line = bytearray()
while True:
    char = os.read(0, 1)
    if char == b"\n":
        break
    if not char or len(line) > 262144:
        raise SystemExit("Invalid OpenCode bootstrap")
    line.extend(char)
config = json.loads(line)
url = config["url"]
token = config["token"]
if not url.startswith("http://127.0.0.1:") or not token.isalnum() or len(token) != 64:
    raise SystemExit("Invalid local gateway")
env = {key: value for key, value in os.environ.items()
       if key in {"HOME", "PATH", "TERM", "LANG", "LC_ALL", "TMPDIR", "PROOT_TMP_DIR"}}
# A fresh config home per run: a global opencode.json planted by a previous command is never loaded.
config_home = tempfile.mkdtemp(prefix="ren-opencode-")
env.update({
    "REN_GATEWAY_TOKEN": token,
    "OPENCODE_CONFIG_CONTENT": config["config"],
    "OPENCODE_PERMISSION": config["permission"],
    "XDG_CONFIG_HOME": config_home,
    "OPENCODE_DISABLE_PROJECT_CONFIG": "1",
    "OPENCODE_DISABLE_AUTOUPDATE": "1",
    "OPENCODE_DISABLE_MODELS_FETCH": "1",
    "OPENCODE_DISABLE_LSP_DOWNLOAD": "1",
    "OPENCODE_DISABLE_DEFAULT_PLUGINS": "1",
    "OPENCODE_DISABLE_CLAUDE_CODE": "1",
    "OPENCODE_DISABLE_TERMINAL_TITLE": "1",
    "NO_PROXY": "127.0.0.1,localhost",
})
os.execvpe("opencode", ["opencode", "acp"], env)
