#!/usr/bin/env bash
# Install flit-cli — Flit's desktop companion, the LocalSend v2.2 command line
# (same protocol stack as the Android app).
#
#   ./install-cli.sh                build from source, install to ~/.local
#   ./install-cli.sh --zip F.zip    install a prebuilt distribution zip (CI artifact)
#   ./install-cli.sh --prefix DIR   install under DIR instead of ~/.local
#
# Installs $prefix/lib/flit-cli and two guarded launchers: flit-cli (one-shot)
# and flit (interactive shell).
# (refuses Javas older than 21 with a readable message, instead of the JVM's
# JNI cry). No sudo. Building needs JDK 21 too.
set -euo pipefail

prefix="$HOME/.local"
zip_src=""
repo="$(cd "$(dirname "$0")" && pwd)"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --zip) [[ $# -ge 2 ]] || { echo "--zip needs a file" >&2; exit 2; }; zip_src="$2"; shift 2 ;;
    --prefix) [[ $# -ge 2 ]] || { echo "--prefix needs a directory" >&2; exit 2; }; prefix="$2"; shift 2 ;;
    -h|--help) sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "usage: $0 [--zip FILE] [--prefix DIR]" >&2; exit 2 ;;
  esac
done

# The distribution zip: given, or freshly built from this checkout.
# Java quality gate first — both paths need it (gradle for the build, java 21
# for the installed bin). The repo pins its JDK in env.sh; honor it when the
# ambient java won't do.
if [[ -f "$repo/env.sh" ]]; then source "$repo/env.sh"; fi
# Bake the repo's JDK into both launchers so `flit` works in a fresh terminal
# without the caller sourcing env.sh first.
baked_java="${JAVA_HOME:-}"
# Probe the binary that actually runs. Gradle and the installed launchers honor
# JAVA_HOME, so a PATH-only probe can pass on java 21 and then run java 11.
flit_java_bin() {
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then printf '%s' "$JAVA_HOME/bin/java"; else printf 'java'; fi
}
flit_java_major() {
  local bin; bin="$(flit_java_bin)"
  { command -v "$bin" >/dev/null 2>&1 && "$bin" -version 2>&1 | head -1; } \
    | sed -nE 's/.*"([0-9]+).*/\1/p' || true
}
jmajor="$(flit_java_major)"
[[ "$jmajor" =~ ^[0-9]+$ ]] || jmajor=0
if [[ "$jmajor" -lt 21 ]]; then
  echo "flit-cli is a JDK 21 program (java found: ${jmajor:-none}) — source env.sh first, or set JAVA_HOME" >&2
  exit 1
fi

if [[ -n "$zip_src" ]]; then
  [[ -f "$zip_src" ]] || { echo "no such zip: $zip_src" >&2; exit 2; }
else
  cd "$repo"
  ./gradlew --console=plain :harness:installDist :harness:distZip
  zip_src="$(ls -t harness/build/distributions/flit-cli-*.zip | head -1)"
fi

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
unzip -q "$zip_src" -d "$stage"
# The zip wraps a single flit-cli-<version>/ directory.
root="$(find "$stage" -mindepth 1 -maxdepth 1 -type d | head -1)"

mkdir -p "$prefix/lib" "$prefix/bin"
rm -rf "$prefix/lib/flit-cli"
cp -a "$root" "$prefix/lib/flit-cli"
chmod +x "$prefix/lib/flit-cli/bin/flit-cli"

# The launcher: same java-quality gate at run time, in one readable line —
# the Gradle start script's alternative is a stack trace about class file
# versions, which is no way to greet a user.
rm -f "$prefix/bin/flit-cli" "$prefix/bin/flit"
cat > "$prefix/bin/flit-cli" <<'LAUNCHER'
#!/usr/bin/env bash
baked_java="__FLIT_BAKED_JAVA__"
if [[ -z "${JAVA_HOME:-}" && -n "$baked_java" && -x "$baked_java/bin/java" ]]; then export JAVA_HOME="$baked_java"; fi
if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then java_bin="$JAVA_HOME/bin/java"; else java_bin=java; fi
jv="$( { command -v "$java_bin" >/dev/null 2>&1 && "$java_bin" -version 2>&1 | head -1; } | sed -nE 's/.*"([0-9]+).*/\1/p')"
[[ "$jv" =~ ^[0-9]+$ ]] || jv=0
if [[ "$jv" -lt 21 ]]; then
  echo "flit-cli needs JDK 21 (java found: ${jv:-none}) — set JAVA_HOME or put java 21 first on PATH" >&2
  exit 1
fi
exec "$(cd "$(dirname "$0")" && pwd)/../lib/flit-cli/bin/flit-cli" "$@"
LAUNCHER
chmod +x "$prefix/bin/flit-cli"

# The interactive shell launcher: same Java gate, one explicit main class, and
# a stdout TTY hint consumed by the shell's theme detection.
cat > "$prefix/bin/flit" <<'SHELL_LAUNCHER'
#!/usr/bin/env bash
baked_java="__FLIT_BAKED_JAVA__"
if [[ -z "${JAVA_HOME:-}" && -n "$baked_java" && -x "$baked_java/bin/java" ]]; then export JAVA_HOME="$baked_java"; fi
if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then java_bin="$JAVA_HOME/bin/java"; else java_bin=java; fi
jv="$( { command -v "$java_bin" >/dev/null 2>&1 && "$java_bin" -version 2>&1 | head -1; } | sed -nE 's/.*"([0-9]+).*/\1/p')"
[[ "$jv" =~ ^[0-9]+$ ]] || jv=0
if [[ "$jv" -lt 21 ]]; then
  echo "flit needs JDK 21 (java found: ${jv:-none}) — set JAVA_HOME or put java 21 first on PATH" >&2
  exit 1
fi
here="$(cd "$(dirname "$0")" && pwd)"
if [[ -t 1 ]]; then export FLIT_TTY=1; else export FLIT_TTY=0; fi
exec "$java_bin" -cp "$here/../lib/flit-cli/lib/*" \
  -Dorg.slf4j.simpleLogger.defaultLogLevel=warn \
  app.flit.share.harness.FlitShellKt "$@"
SHELL_LAUNCHER
chmod +x "$prefix/bin/flit"
python3 - "$baked_java" "$prefix/bin/flit-cli" "$prefix/bin/flit" <<'PY'
import sys
value, *paths = sys.argv[1:]
for path in paths:
    with open(path, encoding="utf-8") as handle:
        text = handle.read()
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text.replace("__FLIT_BAKED_JAVA__", value))
PY

echo "installed: $prefix/bin/flit-cli (one-shot), $prefix/bin/flit (shell) -> $prefix/lib/flit-cli"
if ! command -v flit-cli >/dev/null 2>&1; then
  echo "note: $prefix/bin is not on PATH — add it to use flit directly"
fi
echo "--- smoke: the bins answer ---"
"$prefix/bin/flit-cli" | head -2
printf '' | "$prefix/bin/flit" | head -2
