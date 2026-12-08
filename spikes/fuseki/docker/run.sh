#!/bin/sh
# Runs Fuseki and starts it again when the JVM dies, so `CrashTest` can kill the JVM with SIGKILL and
# find the server back on the same port. Killing the container instead leaves Podman's port forward
# behind on some machines.
trap 'kill "$(cat /fuseki/fuseki.pid)"; exit 0' TERM INT
while true; do
  java $JAVA_OPTIONS -jar /fuseki/fuseki-server.jar --config=/fuseki/config.ttl --port=3030 &
  echo $! > /fuseki/fuseki.pid
  wait $!
done
