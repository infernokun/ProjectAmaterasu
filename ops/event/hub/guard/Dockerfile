# hub-guard: keeps the apps' sessions and chat roles in step with the directory (see guard.sh)
FROM alpine:3.24.4
RUN apk add --no-cache bash curl jq postgresql-client mariadb-client \
  && adduser -D -H -u 10001 guard
COPY --chmod=755 guard.sh /usr/local/bin/guard.sh
USER guard
ENTRYPOINT ["/usr/local/bin/guard.sh"]
