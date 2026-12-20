FROM golang:1.24-alpine AS builder
WORKDIR /src
COPY go.mod ./
RUN go mod download || true
COPY . .
RUN go mod tidy && CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/blowunlock-relay ./cmd/blowunlock-relay

FROM alpine:3.21
RUN apk add --no-cache ca-certificates && adduser -D -H -u 10001 relay && mkdir -p /data && chown relay:relay /data
USER relay
COPY --from=builder /out/blowunlock-relay /usr/local/bin/blowunlock-relay
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/blowunlock-relay"]
