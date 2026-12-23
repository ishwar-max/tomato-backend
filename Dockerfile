FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY . .
RUN mkdir -p out/web && javac -d out *.java && cp openapi.json docs.html out/ && cp index.html app.js style.css out/web/

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/out ./out
ENV PORT=3000
EXPOSE 3000
CMD ["java", "-cp", "out", "tomato.Main"]
