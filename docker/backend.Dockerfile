FROM eclipse-temurin:25-jre

WORKDIR /opt/shopmall
ENV FILE_STORAGE_PATH=/opt/shopmall/storage \
    LOG_STORAGE_PATH=/opt/shopmall/logs

RUN groupadd --gid 10001 shopmall \
    && useradd --uid 10001 --gid 10001 --home-dir /opt/shopmall --no-create-home shopmall \
    && install -d -m 0750 -o 10001 -g 10001 storage logs

COPY --chmod=0444 backend.jar ./

VOLUME ["/opt/shopmall/storage", "/opt/shopmall/logs"]
EXPOSE 8080
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/opt/shopmall/backend.jar"]
