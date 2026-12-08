#!/bin/sh
# Downloads the Fuseki server jar the image is built from, and refuses it unless its SHA-256 matches.
set -eu

JENA_VERSION=6.3.0
JENA_SHA256=67f8b4f6ee0013ee46a8d8cc1a056513ecbb624aee545113f45538c7c1aacc96

cd "$(dirname "$0")"
curl -sSf -o fuseki-server.jar.part \
  "https://repo1.maven.org/maven2/org/apache/jena/jena-fuseki-server/${JENA_VERSION}/jena-fuseki-server-${JENA_VERSION}.jar"
echo "${JENA_SHA256}  fuseki-server.jar.part" | shasum -a 256 -c -
mv fuseki-server.jar.part fuseki-server.jar
