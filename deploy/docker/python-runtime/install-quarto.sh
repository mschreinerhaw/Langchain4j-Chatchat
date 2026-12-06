#!/bin/sh
set -eu

version=1.11.9
case "$1" in
  amd64) checksum=9d037baa3b38ffac7217edca1d2e53760b0fab4d5749220740a32056e03a1530 ;;
  arm64) checksum=8a96da89026c8cba0fc2607f62d99836eae8c5b65465b5d476af16f54c10d191 ;;
  *) echo 'Unsupported Quarto architecture' >&2; exit 1 ;;
esac

archive=${2:-}
if [ -z "$archive" ]; then
  archive=$(mktemp)
  trap 'rm -f "$archive"' EXIT
  curl -fsSL --retry 2 "https://github.com/quarto-dev/quarto-cli/releases/download/v$version/quarto-$version-linux-$1.tar.gz" -o "$archive"
fi
printf '%s  %s\n' "$checksum" "$archive" | sha256sum -c -
mkdir -p /opt/quarto
tar -xzf "$archive" --strip-components=1 -C /opt/quarto
ln -s /opt/quarto/bin/quarto /usr/local/bin/quarto
test "$(quarto --version)" = "$version"
