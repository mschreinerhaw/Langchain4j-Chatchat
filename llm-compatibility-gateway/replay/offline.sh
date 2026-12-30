#!/bin/sh
set -eu
# Run from the gateway root after npm ci. No HTTP traffic leaves loopback.
if [ "${1:-}" = "--customer-records" ]; then
  shift
  exec node replay/customer-replay.mjs "$@" --verify
fi
if [ "${1:-}" = "--archive" ]; then
  shift
  exec node replay/field.mjs "$@"
fi
npm test
npm run build
node --test tests/runtime-http.test.mjs
node replay/baseline.mjs
cargo build --manifest-path native/Cargo.toml --release --locked --offline -j 3
cp native/target/release/libgateway_native.so native/gateway.node
node replay/matrix.mjs
node replay/history-matrix.mjs
node replay/check.mjs
node replay/field-json.mjs
node replay/http.mjs
node --test tests/normalize.test.mjs tests/field.test.mjs tests/history.test.mjs tests/runtime-session.test.mjs
node replay/field.mjs "$@"
if [ -d excel-once ]; then
  node replay/audit.mjs excel-once
  node replay/derived.mjs excel-once
fi
