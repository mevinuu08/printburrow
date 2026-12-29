# A Linux computer that prints: CUPS, its conformance tests, and Avahi to find printers.
FROM debian:trixie-slim
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
  cups cups-client cups-ipp-utils cups-filters avahi-daemon avahi-utils libnss-mdns dbus ghostscript poppler-utils curl python3 python3-pil >/dev/null \
  && rm -rf /var/lib/apt/lists/*
COPY start.sh /start.sh
CMD ["sh", "/start.sh"]
