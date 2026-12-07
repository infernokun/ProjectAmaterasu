# Hoshizora Tea's staff portal, on port 80 of the lab network only.
FROM alpine:3.23.8
RUN apk add --no-cache python3 && adduser -D -H -s /sbin/nologin shop
COPY app.py /app/app.py
USER shop
EXPOSE 80
CMD ["python3", "-u", "/app/app.py"]
