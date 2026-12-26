FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY . .
ARG VITE_XSRF_COOKIE_NAME=XSRF-TOKEN
ARG VITE_XSRF_HEADER_NAME=X-XSRF-TOKEN
ENV VITE_XSRF_COOKIE_NAME=$VITE_XSRF_COOKIE_NAME
ENV VITE_XSRF_HEADER_NAME=$VITE_XSRF_HEADER_NAME
RUN npm run build

FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80