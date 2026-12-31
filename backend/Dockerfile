FROM golang:1.22-alpine AS builder
RUN apk add --no-cache gcc musl-dev sqlite-dev
WORKDIR /app
COPY go.mod ./
COPY . .
RUN go mod tidy && CGO_ENABLED=1 go build -o /nexus-backend main.go

FROM alpine:3.20
RUN apk add --no-cache ca-certificates ffmpeg sqlite-libs
WORKDIR /data
COPY --from=builder /nexus-backend /usr/local/bin/nexus-backend
ENV NEXUS_BIND_ADDR=0.0.0.0:8765
ENV NEXUS_SESSION_DB=file:/data/nexus_session.db?_foreign_keys=on
EXPOSE 8765
CMD ["nexus-backend"]
