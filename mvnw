#!/bin/sh
# ----------------------------------------------------------------------------
# Licensed to the Apache Software Foundation (ASF)
# Maven Wrapper Script (version 3.3.2)
# ----------------------------------------------------------------------------

set -e

MAVEN_PROJECTBASEDIR="${MAVEN_BASEDIR:-$(dirname "$0")}"
MVNW_PROPS="$MAVEN_PROJECTBASEDIR/.mvn/wrapper/maven-wrapper.properties"

# Read distributionUrl from properties
MVNW_DIST_URL=$(grep '^distributionUrl=' "$MVNW_PROPS" | cut -d= -f2-)
MVNW_DIST_FILENAME=$(basename "$MVNW_DIST_URL")
MVNW_DIST_NAME="${MVNW_DIST_FILENAME%.zip}"

M2_HOME="${HOME}/.m2/wrapper/dists/${MVNW_DIST_NAME}"
MVN_CMD="${M2_HOME}/bin/mvn"

if [ ! -x "$MVN_CMD" ]; then
  echo "[INFO] Downloading Maven: $MVNW_DIST_NAME ..."
  TMP_DIR=$(mktemp -d)
  TMP_ZIP="$TMP_DIR/$MVNW_DIST_FILENAME"

  if command -v curl >/dev/null 2>&1; then
    curl -fsSL "$MVNW_DIST_URL" -o "$TMP_ZIP"
  elif command -v wget >/dev/null 2>&1; then
    wget -q "$MVNW_DIST_URL" -O "$TMP_ZIP"
  else
    echo "[ERROR] curl or wget is required to download Maven." >&2
    exit 1
  fi

  echo "[INFO] Extracting to $M2_HOME ..."
  mkdir -p "${HOME}/.m2/wrapper/dists"
  unzip -q "$TMP_ZIP" -d "${HOME}/.m2/wrapper/dists/"
  rm -rf "$TMP_DIR"
fi

exec "$MVN_CMD" "$@"
