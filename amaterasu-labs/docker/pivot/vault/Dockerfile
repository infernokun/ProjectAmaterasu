# vault: only on the core network; deploy logs in with the password left on jump.
FROM alpine:3.23.8
RUN apk add --no-cache openssh-server busybox-extras \
 && rm -f /etc/ssh/ssh_host_* \
 && adduser -D -s /bin/sh deploy \
 && echo 'deploy:tea-kettle-42' | chpasswd \
 && adduser -D -H -s /sbin/nologin www
COPY sshd.conf /etc/ssh/sshd_config.d/amaterasu.conf
COPY www/ /var/www/
COPY --chown=deploy:deploy flag.txt /home/deploy/flag.txt
COPY entrypoint.sh /usr/local/sbin/vault-entrypoint
EXPOSE 22 8080
ENTRYPOINT ["/usr/local/sbin/vault-entrypoint"]
