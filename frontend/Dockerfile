# Base images are pinned by tag AND multi-arch index digest (see backend/Dockerfile).

# Build the static React app
FROM node:26.15.0-alpine@sha256:86e5f875d14818ce8131f24a3e8936c20694140045b8f03b645e60534852424e AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci
COPY . .
# Build-time flag: demo login buttons are compiled in only when this is "true"
ARG VITE_DEMO_MODE=false
ENV VITE_DEMO_MODE=$VITE_DEMO_MODE
RUN npm run build

# Serve it with nginx, which also forwards /api to the backend.
# The unprivileged variant runs as uid 101 and listens on 8080 (no root, no capabilities needed).
FROM nginxinc/nginx-unprivileged:1.31.7-alpine@sha256:b5047b9b76845eac124358373c6852377c52e4b05834a47647e955dd91cb8f1e
# A template: the image renders it with envsubst at start-up (see default.conf.template).
# Rate limits per client IP; override at run time with -e / compose environment.
ENV NGINX_RATE_API=120r/m NGINX_BURST_API=60 \
    NGINX_RATE_LOGIN=10r/m NGINX_BURST_LOGIN=5 \
    NGINX_RATE_REGISTER=5r/m NGINX_BURST_REGISTER=2 \
    NGINX_RATE_HOLD=10r/m NGINX_BURST_HOLD=5
# Only these variables are substituted into the template, so nginx's own $variables are never touched.
ENV NGINX_ENVSUBST_FILTER=^NGINX_(RATE|BURST)_
COPY default.conf.template /etc/nginx/templates/default.conf.template
# Not in conf.d: that directory is rendered/included wholesale, snippets are included explicitly.
COPY security-headers.conf /etc/nginx/snippets/security-headers.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=5s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8080/healthz || exit 1
