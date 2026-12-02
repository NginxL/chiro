# syntax=docker/dockerfile:1

# --- Web app ----------------------------------------------------------------
FROM node:26-alpine AS web
WORKDIR /src/web
COPY web/package.json web/pnpm-lock.yaml ./
# Install exactly the pnpm version pinned in package.json's packageManager field.
RUN npm install -g "pnpm@$(node -p "require('./package.json').packageManager.split('@')[1].split('+')[0]")" \
 && pnpm install --frozen-lockfile
COPY web/ ./
RUN pnpm build

# --- Server -----------------------------------------------------------------
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN chmod +x gradlew && ./gradlew --version --no-daemon
COPY core core
COPY server server
COPY cli cli
COPY tools tools
# The starter scheme for `chiro init` is bundled from the format docs.
COPY docs/vault-format docs/vault-format
COPY --from=web /src/web/dist web/dist
# Tests and lint already ran in CI's build job; this stage only packages.
RUN ./gradlew :server:installDist :cli:installDist --no-daemon -x test

# --- Runtime ----------------------------------------------------------------
FROM eclipse-temurin:25-jre
# OCR: OCRmyPDF with Ghostscript and Tesseract's German and English
# data, about 400 MB. Its own layer, before the app, so a new build of chiro reuses it.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ocrmypdf tesseract-ocr-deu tesseract-ocr-eng \
 && rm -rf /var/lib/apt/lists/*
# Backups: restic's own release, pinned and checked, since the distribution's is old.
# rclone, which restic starts for a target on one of rclone's remotes, such as pCloud:
# rclone's own release, pinned and checked the same way; only its binary is kept.
# A new version: change the version and its checksums, one per architecture (SHA256SUMS of the
# release on GitHub), here and in ci.yml. rclone's arguments must not start with RCLONE_: an ARG is in the RUN step's
# environment, and rclone reads every variable that starts so as one of its flags (its version
# would be --version, and rclone version would fail).
ARG RESTIC_VERSION=0.20.0
ARG RESTIC_SHA256_amd64=0ccd9fa7885074a24603b051e01bf9bd8b5e45d6a1791e9d9887e9e9372107f7
ARG RESTIC_SHA256_arm64=1188daded239bccb5952a01d2ad33e77a0d3dc34f9d9fc1e7fdda618d44938ef
ARG VERSION_RCLONE=1.76.0
ARG SHA256_RCLONE_amd64=b00f00b3266c3764413afe599d3ec316f6f43b3e0ea8a0bc1d186d2133e46df7
ARG SHA256_RCLONE_arm64=ee169016675e23a69d77240565133ff7dbc9b33d16fa8f7053d4af39f1eaeb78
# tini, a tiny init: PID 1 reaps the rclone processes restic leaves behind, which the JVM
# would not, and passes signals on. Its own static release, pinned and checked the same way.
ARG VERSION_TINI=0.19.0
ARG SHA256_TINI_amd64=c5b0666b4cb676901f90dfcb37106783c5fe2077b04590973b885950611b30ee
ARG SHA256_TINI_arm64=eae1d3aa50c48fb23b8cbdf4e369d0910dfc538566bfd09df89a774aa84a48b9
# The image is built for linux/amd64 and linux/arm64; BuildKit sets TARGETARCH to either, and
# each download is checked against that architecture's sum.
ARG TARGETARCH
RUN apt-get update \
 && apt-get install -y --no-install-recommends bzip2 ca-certificates curl unzip \
 && case "${TARGETARCH}" in \
      amd64) RESTIC_SHA256="${RESTIC_SHA256_amd64}"; SUM_RCLONE="${SHA256_RCLONE_amd64}"; SUM_TINI="${SHA256_TINI_amd64}" ;; \
      arm64) RESTIC_SHA256="${RESTIC_SHA256_arm64}"; SUM_RCLONE="${SHA256_RCLONE_arm64}"; SUM_TINI="${SHA256_TINI_arm64}" ;; \
      *) echo "unsupported architecture: ${TARGETARCH}" >&2; exit 1 ;; \
    esac \
 && curl -fsSL -o /tmp/restic.bz2 "https://github.com/restic/restic/releases/download/v${RESTIC_VERSION}/restic_${RESTIC_VERSION}_linux_${TARGETARCH}.bz2" \
 && echo "${RESTIC_SHA256}  /tmp/restic.bz2" | sha256sum -c - \
 && bunzip2 -c /tmp/restic.bz2 > /usr/local/bin/restic \
 && chmod 755 /usr/local/bin/restic \
 && rm /tmp/restic.bz2 \
 && curl -fsSL -o /tmp/rclone.zip "https://github.com/rclone/rclone/releases/download/v${VERSION_RCLONE}/rclone-v${VERSION_RCLONE}-linux-${TARGETARCH}.zip" \
 && echo "${SUM_RCLONE}  /tmp/rclone.zip" | sha256sum -c - \
 && unzip -p /tmp/rclone.zip "rclone-v${VERSION_RCLONE}-linux-${TARGETARCH}/rclone" > /usr/local/bin/rclone \
 && chmod 755 /usr/local/bin/rclone \
 && rm /tmp/rclone.zip \
 && curl -fsSL -o /usr/local/bin/tini "https://github.com/krallin/tini/releases/download/v${VERSION_TINI}/tini-static-${TARGETARCH}" \
 && echo "${SUM_TINI}  /usr/local/bin/tini" | sha256sum -c - \
 && chmod 755 /usr/local/bin/tini \
 && apt-get purge -y bzip2 curl unzip && apt-get autoremove -y \
 && rm -rf /var/lib/apt/lists/* \
 && restic version \
 && rclone version \
 && tini --version
WORKDIR /app
COPY --from=build /src/server/build/install/chiro-server/ /app/
# The admin CLI: docker exec <container> chiro doctor /vault
COPY --from=build /src/cli/build/install/chiro/ /opt/chiro/

ARG CHIRO_VERSION=dev
ARG CHIRO_COMMIT=unknown
# The server's JVM takes half of the container's memory as heap; OCR and `docker exec … chiro …`
# share the rest (a default in the image, not in every compose file).
ENV CHIRO_VERSION=${CHIRO_VERSION} \
    CHIRO_COMMIT=${CHIRO_COMMIT} \
    CHIRO_PORT=8080 \
    CHIRO_SERVER_OPTS=-XX:MaxRAMPercentage=50 \
    PATH=/opt/chiro/bin:${PATH}

# restic's cache lives with the instance's data, so a new container does not read the repository
# again from scratch.
ENV RESTIC_CACHE_DIR=/data/restic-cache

# The vault is mounted at /vault, the instance's data folder at /data. A container
# started on an empty /vault logs a setup link. Both folders exist in the image, so
# chiro starts even when one is not mounted; mount both. An unmounted /data is not used: passkeys
# and the backups' status then stay in the vault's .chiro/, and mirrors are off.
ENV CHIRO_VAULT=/vault
RUN mkdir -p /vault /data && chown 99:100 /vault /data

# Without --user (or compose's user:), chiro runs as nobody:users (99:100), the owner NAS shares
# usually give files. docker/compose.yaml runs it as CHIRO_UID:CHIRO_GID instead.
USER 99:100
EXPOSE 8080
# tini as PID 1, so it works under compose and docker run alike; -s
# keeps it reaping when a runtime's own init (compose's init: true) is PID 1 instead.
ENTRYPOINT ["/usr/local/bin/tini", "-s", "--", "/app/bin/chiro-server"]
