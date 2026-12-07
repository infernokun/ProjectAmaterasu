# jump: the ops wiki and an SSH server, on both lab networks.
FROM alpine:3.23.8
RUN apk add --no-cache openssh-server openssh-client busybox-extras \
 && rm -f /etc/ssh/ssh_host_* \
 && adduser -D -s /bin/sh ops \
 && echo 'ops:*' | chpasswd -e \
 && adduser -D -H -s /sbin/nologin www
COPY sshd.conf /etc/ssh/sshd_config.d/amaterasu.conf
COPY www/ /var/www/
COPY --chown=ops:ops home/ /home/ops/
COPY entrypoint.sh /usr/local/sbin/jump-entrypoint
RUN chmod 700 /home/ops && chmod 600 /home/ops/.ash_history
EXPOSE 22 80
ENTRYPOINT ["/usr/local/sbin/jump-entrypoint"]
