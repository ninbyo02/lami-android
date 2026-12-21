FROM node:24-bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends git ca-certificates && rm -rf /var/lib/apt/lists/*
ARG BEDBOO_COMMIT=1d8d2ae4e7b5c062f71a6373b7aede65d6810bb9
RUN git clone https://github.com/LiteLDev/bedboo.git /opt/bedboo && cd /opt/bedboo && git checkout --detach "$BEDBOO_COMMIT" && corepack enable
WORKDIR /opt/bedboo
RUN mkdir -p packages/lami-gateway /auth && chown -R node:node /opt/bedboo /auth
COPY --chown=node:node package.json gateway.mjs adapters.mjs main.mjs packages/lami-gateway/
USER node
RUN pnpm install --no-frozen-lockfile && node -e "const m=require('module').createRequire('/opt/bedboo/packages/lami-gateway/package.json'); if(typeof m('bedboo').createBot!=='function')process.exit(1)"
COPY --chown=node:node auth.mjs smoke-bedrock.mjs packages/lami-gateway/
WORKDIR /opt/bedboo/packages/lami-gateway
ENV PORT=8787 LAMI_MODE=mock BDS_AUTH_CACHE=/auth
EXPOSE 8787
CMD ["node","main.mjs"]
