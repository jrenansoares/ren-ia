import json
from pathlib import Path
import shlex
import subprocess
import sys


def command(args, timeout=20):
    return subprocess.run(args, capture_output=True, text=True, timeout=timeout)


release = {}
for line in Path('/etc/os-release').read_text().splitlines():
    if '=' in line and not line.startswith('#'):
        key, value = line.split('=', 1)
        parts = shlex.split(value)
        release[key] = parts[0] if parts else ''

result = dict(linuxVersion=release.get('PRETTY_NAME') or release.get('NAME') or 'Linux',
              updatesChecked='--updates' in sys.argv, linuxPackageUpdates=None)

if result['updatesChecked']:
    plan = command(['apt-get', '-s', '--with-new-pkgs', 'upgrade'], timeout=60)
    if plan.returncode != 0:
        raise RuntimeError(plan.stderr.strip() or 'Unable to inspect Ubuntu package updates')
    packages = {line.split()[1].split(':')[0] for line in plan.stdout.splitlines() if line.startswith('Inst ')}
    result['linuxPackageUpdates'] = len(packages)

print('PROJETO_IA_MANAGED_ENV=' + json.dumps(result, separators=(',', ':')))
