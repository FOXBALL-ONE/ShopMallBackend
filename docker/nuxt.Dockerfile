FROM node:24-bookworm-slim

ARG NUXT_ARCHIVE
WORKDIR /app
ADD --chown=node:node ${NUXT_ARCHIVE} ./

ENV HOST=0.0.0.0 \
    PORT=3000 \
    NODE_ENV=production

EXPOSE 3000
USER node
CMD ["node", "server/index.mjs"]
