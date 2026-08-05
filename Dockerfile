FROM eclipse-temurin:21-jdk-jammy AS build

WORKDIR /build
COPY src ./src
RUN mkdir out && javac --add-modules jdk.httpserver -encoding UTF-8 -d out \
    src/main/java/jp/mizumori/App.java

FROM eclipse-temurin:21-jre-jammy

ENV PORT=5000 \
    DATA_FILE=/app/data/mizumori.tsv \
    WEB_ROOT=/app

WORKDIR /app
COPY --from=build /build/out ./out
COPY templates ./templates
COPY static ./static
RUN mkdir -p /app/data

EXPOSE 5000
CMD ["java", "--add-modules", "jdk.httpserver", "-cp", "out", "jp.mizumori.App"]
