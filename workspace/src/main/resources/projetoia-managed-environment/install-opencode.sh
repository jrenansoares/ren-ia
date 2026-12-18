set -eu
# OpenCode for the app's programming mode. Version and npm integrity are pinned; the package is the official
# linux-arm64 build published by the OpenCode project on the npm registry. Nothing is piped into a shell.
version='1.19.6'
integrity='sha512-WnlZe6BgxKMeauniWrfiKNSq2tkz4FGwAdsBMeN5WPwsxURVu6Qm2eQuv1SvmJYGEmNKxyVfX3m1worvcP+c9Q=='
url="https://registry.npmjs.org/opencode-linux-arm64/-/opencode-linux-arm64-${version}.tgz"
root="${REN_OPENCODE_ROOT:-/opt/opencode}"
bindir="${REN_OPENCODE_BIN_DIR:-/usr/local/bin}"
installed="$root/$version/opencode"
if [ -x "$installed" ]; then
    out=$("$installed" --version 2>/dev/null || true)
    # Exact match on stdout only: an error message can contain the install path, which contains the version.
    case "$out" in
        "$version"|"v$version")
            mkdir -p "$bindir"
            ln -sfn "$installed" "$bindir/opencode"
            printf '%s\n' "OpenCode $version is already installed."
            exit 0
            ;;
    esac
fi
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
trap 'exit 130' HUP INT TERM
printf '%s\n' 'PROJETO_IA_SETUP:DOWNLOAD'
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
    --connect-timeout 15 --max-time 900 --retry 2 "$url" -o "$scratch/opencode.tgz"
printf '%s\n' 'PROJETO_IA_SETUP:VERIFY'
python3 -I -S - "$scratch/opencode.tgz" "$integrity" <<'PROJETO_IA_OPENCODE_VERIFY'
import base64, hashlib, sys
path, expected = sys.argv[1], sys.argv[2]
digest = hashlib.sha512()
with open(path, 'rb') as archive:
    for block in iter(lambda: archive.read(1 << 20), b''):
        digest.update(block)
if 'sha512-' + base64.b64encode(digest.digest()).decode() != expected:
    sys.stderr.write('OpenCode package integrity mismatch.\n')
    sys.exit(1)
PROJETO_IA_OPENCODE_VERIFY
printf '%s\n' 'PROJETO_IA_SETUP:EXTRACT'
tar -xzf "$scratch/opencode.tgz" -C "$scratch" package/bin/opencode
mkdir -p "$root" "$bindir"
staging="$root/.staging-$version"
rm -rf "$staging"
mkdir -p "$staging"
install -m 0755 "$scratch/package/bin/opencode" "$staging/opencode"
out=$("$staging/opencode" --version 2>/dev/null || true)
case "$out" in
    "$version"|"v$version") ;;
    *)
        rm -rf "$staging"
        printf 'OpenCode %s did not start in this Linux environment: %s\n' "$version" "$out" >&2
        exit 1
        ;;
esac
rm -rf "$root/$version"
mv "$staging" "$root/$version"
ln -sfn "$root/$version/opencode" "$bindir/opencode"
printf '%s\n' 'PROJETO_IA_SETUP:DONE'
