mkdir -p /run/dbus && dbus-daemon --system --fork
avahi-daemon --daemonize --no-chroot
cupsd
echo started
exec sleep infinity
