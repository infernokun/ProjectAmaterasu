# Linux Box Hunt: the archive server, reached directly as the lab's bastion.
FROM alpine:3.23.8 AS content
RUN apk add --no-cache python3
COPY generate.py /generate.py
RUN python3 /generate.py /out

FROM amaterasu-labs/bastion:1.0
RUN apt-get update \
 && apt-get install -y --no-install-recommends file cron \
 && rm -rf /var/lib/apt/lists/* \
 && useradd -m -s /bin/bash player \
 && useradd -r -M -d /nonexistent -s /usr/sbin/nologin ghost
COPY --from=content /out/ /
COPY motd /etc/motd
COPY rename-crontab.sh /etc/amaterasu/login.d/10-crontab.sh
RUN chown -R player:player /home/player \
 && while read -r user path; do chown "$user" "$path"; done < /.owners && rm /.owners \
 && chown player:crontab /var/spool/cron/crontabs/player \
 && chmod 600 /var/spool/cron/crontabs/player \
 && chown root:crontab /var/spool/cron/crontabs \
 && chmod 1730 /var/spool/cron/crontabs
