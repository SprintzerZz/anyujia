# 构建: 先在仓库根目录执行 mvn -DskipTests package,再执行
#   docker build -f deploy/docker/Dockerfile --build-arg MODULE=im-server   -t box-im/im-server:latest .
#   docker build -f deploy/docker/Dockerfile --build-arg MODULE=im-platform -t box-im/im-platform:latest .
FROM eclipse-temurin:17-jre

ARG MODULE

# im-platform 生成合同 PDF 需要中文字体
RUN if [ "$MODULE" = "im-platform" ]; then \
      apt-get update && apt-get install -y --no-install-recommends fonts-wqy-microhei && \
      rm -rf /var/lib/apt/lists/*; \
    fi

WORKDIR /app
COPY ${MODULE}/target/${MODULE}.jar /app/app.jar

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"

# exec 让 java 成为 1 号进程,才能直接收到 K8s 发出的 SIGTERM 并执行优雅下线
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
