FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS runtime
FROM postgres:17-alpine@sha256:84962f84a57fd2e6333de040999ad81cb6497e10bbf428579955fec06c5db325
RUN apk upgrade --no-cache && rm /usr/local/bin/gosu
COPY --from=runtime /opt/java/openjdk /opt/java/openjdk
WORKDIR /gate
COPY --chmod=0444 *.jar /gate/
COPY --chmod=0555 entry /gate/entry
USER 70:70
ENTRYPOINT ["/gate/entry"]
CMD ["demo"]
