# agentscope-builder Dockerfile
# 多阶段构建:Maven 编译 → JRE 运行
# 配置不烤进镜像,运行时通过 SPRING_PROFILES_ACTIVE=docker 激活容器内配置
#
# 构建(在项目根目录执行):
#   docker build -t agentscope-builder:v1.0.0-dev -f agentscope-examples/agents/agentscope-builder/Dockerfile .
# 运行(compose):
#   docker compose -f docker-compose-all.yml up -d agentscope

# ============ 构建阶段 ============
FROM maven:3.9-eclipse-temurin-17 AS builder

WORKDIR /build
# 1. 替换 Ubuntu 24.04 (Noble) 新的 deb822 软件源，并安装 Node.js 与 npm
RUN sed -i 's/archive.ubuntu.com/mirrors.aliyun.com/g' /etc/apt/sources.list.d/ubuntu.sources && \
    sed -i 's/security.ubuntu.com/mirrors.aliyun.com/g' /etc/apt/sources.list.d/ubuntu.sources && \
    apt-get update && \
    apt-get install -y nodejs npm && \
    rm -rf /var/lib/apt/lists/*
# 国内 Maven 镜像加速
RUN mkdir -p /root/.m2 && cat > /root/.m2/settings.xml << 'EOF'
<settings>
  <mirrors>
    <mirror>
      <id>aliyun</id>
      <mirrorOf>central</mirrorOf>
      <url>https://maven.aliyun.com/repository/public</url>
    </mirror>
  </mirrors>
</settings>
EOF

# 拷全部源码(简单可靠,首次构建稍慢,后续靠 Docker layer 缓存)
COPY . .

# 构建 builder fat jar(-am 连带编译所有依赖模块)
# 增加 -DdownloadRoot 参数，强制插件从淘宝/华为的 Node.js 镜像源下载
RUN mvn package -pl agentscope-examples/agents/agentscope-builder -am -DskipTests -q

# ============ 运行阶段 ============
FROM eclipse-temurin:17-jre-alpine

RUN apk add --no-cache tzdata && \
    cp /usr/share/zoneinfo/Asia/Shanghai /etc/localtime && \
    echo "Asia/Shanghai" > /etc/timezone

WORKDIR /app

# 拷 fat jar(用通配符避免版本号硬编码)
COPY --from=builder /build/agentscope-examples/agents/agentscope-builder/target/agentscope-builder-*.jar /app/app.jar

EXPOSE 8080

# compose 里设 SPRING_PROFILES_ACTIVE=docker + DASHSCOPE_API_KEY=xxx
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
