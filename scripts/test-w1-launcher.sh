#!/usr/bin/env bash
# Static regression checks for the W1 CLI launchers emitted by install-cli.sh.
#
# install-cli.sh is read as text only. The two launcher scripts embedded in its
# heredocs are extracted and syntax-checked with `bash -n`; nothing is installed,
# built, executed, committed, or fetched. No Gradle, no git, no network.

set -uo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
installer="$repo/install-cli.sh"

fails=0
ok()  { printf 'PASS  %s\n' "$1"; }
bad() { printf 'FAIL  %s\n' "$1"; fails=$((fails + 1)); }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

flit_cli="$tmp/flit-cli"
flit_sh="$tmp/flit"

if [[ ! -f "$installer" ]]; then
  printf 'FAIL  installer missing: %s\n' "$installer"
  exit 1
fi
ok "installer present: $installer"

# Pull one heredoc body out of the installer without running it.
# Matching is by the `<<` opener plus the delimiter name; the body ends at the
# standalone delimiter line.
extract() {
  local delim="$1" dest="$2"
  awk -v d="$delim" '
    !grab && index($0, "<<") && index($0, d) { grab = 1; next }
    grab && $0 == d { exit }
    grab { print }
  ' "$installer" > "$dest"
}

extract LAUNCHER "$flit_cli"
extract SHELL_LAUNCHER "$flit_sh"

# 1. The installer writes both launchers.
if grep -Fq 'cat > "$prefix/bin/flit-cli" <<' "$installer"; then
  ok 'installer writes bin/flit-cli (one-shot)'
else
  bad 'installer writes bin/flit-cli (one-shot)'
fi
if grep -Fq 'cat > "$prefix/bin/flit" <<' "$installer"; then
  ok 'installer writes bin/flit (interactive shell)'
else
  bad 'installer writes bin/flit (interactive shell)'
fi
[[ -s "$flit_cli" ]] && ok 'flit-cli heredoc body extracted (non-empty)' \
                      || bad 'flit-cli heredoc body extracted (non-empty)'
[[ -s "$flit_sh"  ]] && ok 'flit heredoc body extracted (non-empty)' \
                      || bad 'flit heredoc body extracted (non-empty)'

# 2. Both launchers are valid bash (parse only, never run).
if bash -n "$flit_cli" 2>"$tmp/err"; then
  ok 'bash -n: flit-cli launcher parses'
else
  bad "bash -n: flit-cli launcher parses: $(tr '\n' ' ' < "$tmp/err")"
fi
if bash -n "$flit_sh" 2>"$tmp/err"; then
  ok 'bash -n: flit launcher parses'
else
  bad "bash -n: flit launcher parses: $(tr '\n' ' ' < "$tmp/err")"
fi

# 3. The flit launcher names the interactive shell main class.
if grep -Fq 'FlitShellKt' "$flit_sh"; then
  ok 'flit launcher names FlitShellKt'
else
  bad 'flit launcher names FlitShellKt'
fi

# 4. The flit launcher exports the stdout-TTY hint used by theme detection.
if grep -Fq 'export FLIT_TTY=' "$flit_sh"; then
  ok 'flit launcher exports FLIT_TTY'
else
  bad 'flit launcher exports FLIT_TTY'
fi

# 5. The flit launcher prefers JAVA_HOME/bin/java when JAVA_HOME is present.
if grep -Fq 'java_bin="$JAVA_HOME/bin/java"' "$flit_sh"; then
  ok 'flit launcher selects $JAVA_HOME/bin/java as java_bin'
else
  bad 'flit launcher selects $JAVA_HOME/bin/java as java_bin'
fi
if grep -Fq '${JAVA_HOME:-}' "$flit_sh"; then
  ok 'flit launcher guards on JAVA_HOME presence'
else
  bad 'flit launcher guards on JAVA_HOME presence'
fi

# 5b. Both launchers probe the same binary they execute, not PATH java.
if grep -Fq '"$java_bin" -version' "$flit_cli" && grep -Fq '"$java_bin" -version' "$flit_sh"; then
  ok 'both launchers probe the selected java binary'
else
  bad 'both launchers probe the selected java binary'
fi
if grep -Fq 'flit_java_major' "$installer" && grep -Fq '"$bin" -version' "$installer"; then
  ok 'installer gate probes the JAVA_HOME-selected binary'
else
  bad 'installer gate probes the JAVA_HOME-selected binary'
fi

# 6. Neither launcher carries a secret literal.
# Catches key blocks, secret-like assignments, sk-* tokens and long hex blobs;
# FLIT_TTY=, java_bin= and the slf4j level flag are intentionally not matches.
secret_re='-----BEGIN [A-Z ]*PRIVATE KEY-----|(API_?KEY|SECRET|PASSWORD|PASSWD|TOKEN|ACCESS_?KEY|PRIVATE_?KEY)[[:space:]]*=|sk-[A-Za-z0-9]{20,}|[0-9a-fA-F]{40,}'
grep -Eqi -- "$secret_re" "$flit_cli" "$flit_sh"
rc=$?
if (( rc == 1 )); then
  ok 'no secret literal in either launcher'
elif (( rc == 0 )); then
  bad 'no secret literal in either launcher'
else
  bad "no secret literal in either launcher (grep failed, rc=$rc)"
fi

if (( fails > 0 )); then
  printf '\n%d W1 launcher check(s) failed.\n' "$fails"
  exit 1
fi
printf '\nAll W1 launcher static checks passed.\n'
