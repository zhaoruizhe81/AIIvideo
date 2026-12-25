FROM node:24-alpine AS build
WORKDIR /site
ENV NUXT_TELEMETRY_DISABLED=1
COPY package*.json ./
RUN npm ci --no-audit --no-fund
COPY . .
# 构建上下文只有 website，备用清单已在仓库内生成并由 CI 核对。
RUN npm --ignore-scripts run build

FROM node:24-alpine
WORKDIR /site
ENV HOST=0.0.0.0 PORT=3000 NODE_ENV=production AII_DATA_DIR=/data
RUN mkdir /data && chown node:node /data
COPY --from=build /site/.output ./.output
USER node
EXPOSE 3000
CMD ["node", ".output/server/index.mjs"]
