FROM rust:1.101-slim-bookworm AS parser
WORKDIR /src
COPY native/ ./
RUN cargo build --release --locked && cp target/release/libgateway_native.so /gateway.node

FROM node:24-bookworm-slim AS build
WORKDIR /app
COPY package*.json ./
RUN npm ci --no-audit --no-fund
COPY . .
COPY --from=parser /gateway.node native/gateway.node
RUN npm test && npm run build && node replay/check.mjs && npm prune --omit=dev --no-audit --no-fund

FROM python:3.12-slim-bookworm AS runtime
COPY --from=build /usr/local/bin/node /usr/local/bin/node
COPY engine/requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir -r /tmp/requirements.txt && pip check \
    && groupadd -g 1000 node && useradd -m -u 1000 -g node node
COPY engine/worker.py /app/engine/worker.py
ARG GATEWAY_SOURCE_SHA=unknown
LABEL org.opencontainers.image.version="1.2.0-rc.1" org.opencontainers.image.revision="${GATEWAY_SOURCE_SHA}"
ENV NODE_ENV=production
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends openssl ca-certificates libstdc++6 \
    && rm -rf /var/lib/apt/lists/* \
    && install -d -o node -g node -m 0700 /app/data /app/logs /app/certs
COPY --from=build --chown=node:node /app/package.json ./package.json
COPY --from=build --chown=node:node /app/node_modules ./node_modules
COPY --from=build --chown=node:node /app/dist ./dist
COPY --from=parser /gateway.node /app/native/gateway.node
USER node
COPY tests/embedded.test.mjs ./tests/embedded.test.mjs
RUN node --test tests/embedded.test.mjs
EXPOSE 8443 18081
HEALTHCHECK --interval=15s --timeout=5s --start-period=10s --retries=3 \
  CMD ["node", "dist/server/health.js"]
CMD ["node", "dist/server/main.js"]
