FROM node:22-bookworm-slim
WORKDIR /app
COPY package.json server.mjs connections.mjs ./
COPY public ./public
RUN npm run build && install -d -m 0700 -o node -g node /var/lib/iframe-business-verifier
ENV STATE_DIRECTORY=/var/lib/iframe-business-verifier
USER node
EXPOSE 18210
CMD ["node","server.mjs"]
