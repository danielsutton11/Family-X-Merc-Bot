# ---- build
FROM maven:3.9-eclipse-temurin-21 AS build
# The end-to-end tests start a real Postgres, and Postgres refuses to run as root, so build as a normal user.
RUN useradd --create-home builder
USER builder
WORKDIR /home/builder/app
COPY --chown=builder pom.xml .
RUN mvn -q -B dependency:go-offline
COPY --chown=builder src ./src
RUN mvn -q -B package -DskipTests=false

# ---- run
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /home/builder/app/target/merc-bot.jar app.jar
# Memory: Railway bills for what the container holds. Cap the heap (the app needs well under 384 MB), use the
# serial collector (lean, and it hands freed memory back), keep thread stacks small, and restart cleanly
# rather than limp on if memory ever runs out. Override on Railway with a JAVA_OPTS variable if needed.
ENV JAVA_OPTS="-Xms64m -Xmx384m -XX:+UseSerialGC -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=64m -Xss512k -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
