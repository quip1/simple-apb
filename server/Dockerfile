# SPDX-License-Identifier: AGPL-3.0-or-later
FROM golang:1.26-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
ARG VERSION=dev
RUN CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -X main.version=${VERSION}" -o /simpleapb ./cmd/simpleapb

FROM alpine:3.22
RUN apk add --no-cache ffmpeg tzdata ca-certificates && adduser -D -H -u 1000 simpleapb \
    && mkdir -p /data /library && chown simpleapb /data
COPY --from=build /simpleapb /usr/local/bin/simpleapb
USER simpleapb
ENV SIMPLEAPB_LIBRARY=/library SIMPLEAPB_DATA=/data SIMPLEAPB_ADDR=:8080
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=1m --timeout=5s CMD wget -qO- http://127.0.0.1:8080/api/health || exit 1
ENTRYPOINT ["simpleapb"]
CMD ["serve"]
