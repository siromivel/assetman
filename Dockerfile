# syntax=docker/dockerfile:1
# assetman: the Clojure platform with the Python/vectorbt engine embedded via libpython-clj.
#
#   docker build -t assetman:$(git rev-parse --short HEAD) \
#     --build-arg ASSETMAN_COMMIT=$(git rev-parse HEAD) .
#
# The build context has no .git, so without ASSETMAN_COMMIT the server reports its commit
# as "unknown" (MCP serverInfo.version, GET /api/health).
#
# Runs `serve` by default. Any other CLI subcommand works as the container's arguments,
# e.g. `docker compose exec assetman assetman lockbox show`.
#
# Base images are pinned by tag and digest.

ARG PYTHON_IMAGE=python:3.12.15-slim-bookworm@sha256:6a0e06f5ba0b373d051aabd3fffb9b873f27f9a2a3a14bcbe37dee6f0e3bbc70
ARG CLOJURE_IMAGE=clojure:temurin-21-tools-deps-1.12.6.1673-bookworm-slim@sha256:c9e8c8ddfa14f3d49ef31db775bf77368ee6be658f82865d527523045d20a26d
ARG UV_IMAGE=astral/uv:0.12.24@sha256:3af4716e991d6956a41e573eab705d0ee08500cd829ed30293eb8472f372c65a

FROM ${UV_IMAGE} AS uv

# ── Python engine: a venv built from uv.lock ────────────────────────────────────
# Built on the same Python image as the runtime, so the venv's interpreter symlink and
# libpython resolve to the same paths there.
FROM ${PYTHON_IMAGE} AS engine
COPY --from=uv /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    UV_PROJECT_ENVIRONMENT=/app/engine/.venv
WORKDIR /app/engine
COPY engine/pyproject.toml engine/uv.lock ./
RUN uv sync --frozen --no-dev --no-install-project --python /usr/local/bin/python3.12
COPY engine/README.md ./
COPY engine/src ./src
RUN uv sync --frozen --no-dev --no-editable --python /usr/local/bin/python3.12

# ── Clojure platform: dependencies and the classpath ────────────────────────────
# The runtime starts the JVM directly with this classpath, so the Clojure CLI isn't needed
# there. Sources are compiled at load time, as with `clojure -M:run`.
FROM ${CLOJURE_IMAGE} AS platform
WORKDIR /app/platform
COPY platform/deps.edn ./
RUN clojure -Sdeps '{:mvn/local-repo "/opt/m2"}' -P -M:run \
 && clojure -Sdeps '{:mvn/local-repo "/opt/m2"}' -Spath -M:run > /app/classpath

# ── Runtime ─────────────────────────────────────────────────────────────────────
FROM ${PYTHON_IMAGE}
COPY --from=platform /opt/java/openjdk /opt/java/openjdk
COPY --from=platform /opt/m2 /opt/m2
COPY --from=platform /app/classpath /app/classpath
COPY --from=engine /app/engine/.venv /app/engine/.venv
COPY platform/src /app/platform/src
COPY platform/resources /app/platform/resources

# A plain COPY + chmod (no heredoc, no COPY --chmod) so the legacy builder works too.
# Docker without the buildx plugin (e.g. Manjaro's `docker` package on its own) leaves a
# heredoc-written script empty, and the container then fails with "exec format error".
COPY docker/assetman /usr/local/bin/assetman
RUN chmod 0755 /usr/local/bin/assetman \
 && useradd --uid 10001 --user-group --create-home --home-dir /home/assetman assetman \
 && install -d -o assetman -g assetman /data /app/platform/classes

ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:$PATH \
    ASSETMAN_PYTHON=/app/engine/.venv/bin/python \
    ASSETMAN_DATA_DIR=/data \
    NUMBA_CACHE_DIR=/tmp/numba \
    MPLCONFIGDIR=/tmp/matplotlib \
    PYTHONDONTWRITEBYTECODE=1

# Last, so that a new commit alone doesn't invalidate the layers above.
ARG ASSETMAN_COMMIT=""
ENV ASSETMAN_COMMIT=${ASSETMAN_COMMIT}

# libpython-clj (dtype-next) writes generated JNA classes to ./classes at startup, so
# /app/platform/classes must be writable (a tmpfs when the root filesystem is read-only).
USER assetman
WORKDIR /app/platform
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
  CMD python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8080/api/health', timeout=4)"
ENTRYPOINT ["assetman"]
CMD ["serve", "--host", "0.0.0.0", "--port", "8080"]
