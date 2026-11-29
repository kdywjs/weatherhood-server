FROM eclipse-temurin:25-jre-noble
RUN sed -i -E \
    -e 's@http://(archive|security)\.ubuntu\.com/ubuntu/@https://azure.archive.ubuntu.com/ubuntu/@g' \
    -e 's@http://ports\.ubuntu\.com/@https://ports.ubuntu.com/@g' \
    /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=2 -o Acquire::https::Timeout=12 update --error-on=any \
    && apt-get -o Acquire::Retries=2 -o Acquire::https::Timeout=12 install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 weatherhood \
    && useradd --uid 10001 --gid weatherhood --no-create-home weatherhood
WORKDIR /app
COPY build/libs/weatherhood-server-0.0.1-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"]
