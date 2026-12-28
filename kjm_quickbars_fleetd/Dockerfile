ARG BUILD_FROM=alpine:3.21
FROM golang:1.23-alpine AS builder
WORKDIR /src
COPY go.mod ./
COPY cmd ./cmd
COPY internal ./internal
RUN go vet ./... && go test -v ./... && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/kjm-quickbars-fleetd ./cmd/fleetd

FROM ${BUILD_FROM}
RUN apk add --no-cache ca-certificates tzdata
COPY --from=builder /out/kjm-quickbars-fleetd /usr/local/bin/kjm-quickbars-fleetd
ENTRYPOINT ["/usr/local/bin/kjm-quickbars-fleetd"]
