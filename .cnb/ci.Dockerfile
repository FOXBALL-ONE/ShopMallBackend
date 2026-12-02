FROM eclipse-temurin:25-jdk-jammy AS jdk
FROM node:24-bookworm

ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"
COPY --from=jdk /opt/java/openjdk /opt/java/openjdk

RUN apt-get update && apt-get install -y --no-install-recommends python3-yaml \
    && rm -rf /var/lib/apt/lists/* \
    && corepack enable pnpm \
    && corepack install --global pnpm@11.25.0 \
    && pnpm --version \
    && java -version \
    && ssh -V
