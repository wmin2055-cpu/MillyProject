#!/usr/bin/env bash
# 本地构建环境变量，按需修改路径后 source
# 用法: source ./env.sh
export JAVA_HOME="${JAVA_HOME:-/opt/data/tools/jdk/jdk-21.0.13.1+2}"
export PATH="$JAVA_HOME/bin:/opt/data/tools/apache-maven-3.9.9/bin:$PATH"

command -v java >/dev/null && echo "Java: $(java -version 2>&1 | head -1)"
command -v mvn  >/dev/null && echo "Maven: $(mvn -v 2>&1 | head -1)"