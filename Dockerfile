FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY src ./src
RUN mkdir out && javac -d out $(find src/main/java -name '*.java') && cp -r src/main/resources/* out/

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/out ./out
ENV PORT=3000
EXPOSE 3000
CMD ["java", "-cp", "out", "tomato.Main"]
