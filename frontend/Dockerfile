# Build the static React app
FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
# Build-time flag: demo login buttons are compiled in only when this is "true"
ARG VITE_DEMO_MODE=false
ENV VITE_DEMO_MODE=$VITE_DEMO_MODE
RUN npm run build

# Serve it with nginx, which also forwards /api to the backend
FROM nginx:1.29-alpine
# A template: the image renders it with envsubst at start-up (see default.conf.template).
# Rate limits per client IP; override at run time with -e / compose environment.
ENV NGINX_RATE_API=120r/m NGINX_BURST_API=60 \
    NGINX_RATE_LOGIN=10r/m NGINX_BURST_LOGIN=5 \
    NGINX_RATE_REGISTER=5r/m NGINX_BURST_REGISTER=2 \
    NGINX_RATE_HOLD=10r/m NGINX_BURST_HOLD=5
# Only these variables are substituted into the template, so nginx's own $variables are never touched.
ENV NGINX_ENVSUBST_FILTER=^NGINX_(RATE|BURST)_
COPY default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
