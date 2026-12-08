# Apache Jena Fuseki from the release jar on Maven Central. No third-party image: the spike is about
# what Fuseki itself does. `fetch-jar.sh` downloads the jar into this directory and checks its
# SHA-256 first; the build copies it rather than downloading inside the container, because a long
# download through a Podman machine's API connection breaks off.
FROM eclipse-temurin:25-jre

COPY fuseki-server.jar /fuseki/fuseki-server.jar
COPY config.ttl run.sh /fuseki/
RUN mkdir -p /fuseki/databases && chmod +x /fuseki/run.sh

WORKDIR /fuseki
EXPOSE 3030
ENV JAVA_OPTIONS="-Xmx1g"
ENTRYPOINT ["/fuseki/run.sh"]
