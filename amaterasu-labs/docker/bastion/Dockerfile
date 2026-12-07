# The way into a Docker lab: sshd plus a few client tools. Labs use it as is or build on it.
FROM debian:trixie-20261123-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends openssh-server openssh-client curl ca-certificates iproute2 \
      iputils-ping netcat-openbsd less nano procps \
 && rm -rf /var/lib/apt/lists/* /etc/ssh/ssh_host_* \
 && sed -i 's/^session\s\+required\s\+pam_loginuid.so/session optional pam_loginuid.so/' /etc/pam.d/sshd \
 && mkdir -p /run/sshd /etc/amaterasu/login.d \
 && : > /etc/motd

COPY sshd.conf /etc/ssh/sshd_config.d/amaterasu.conf
COPY entrypoint.sh /usr/local/sbin/amaterasu-entrypoint

LABEL org.opencontainers.image.source="https://github.com/infernokun/ProjectAmaterasu"
EXPOSE 22
ENTRYPOINT ["/usr/local/sbin/amaterasu-entrypoint"]
