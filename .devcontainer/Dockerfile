FROM eclipse-temurin:17-jdk-noble AS android
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl git jq python3 ripgrep shellcheck unzip \
 && rm -rf /var/lib/apt/lists/*

# Android SDK, writable because the Gradle plugin may add components.
ENV ANDROID_HOME=/opt/android-sdk
RUN curl -fsSLo /tmp/tools.zip https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip \
 && echo "4e4c464f145a7512b57d088ac6c278c03c9eea610886b35a5e0804e74eedf583  /tmp/tools.zip" | sha256sum -c - \
 && mkdir -p $ANDROID_HOME/cmdline-tools \
 && unzip -q /tmp/tools.zip -d /tmp/tools \
 && mv /tmp/tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest \
 && rm -rf /tmp/tools /tmp/tools.zip \
 && yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null \
 && $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-36" "build-tools;36.0.0" >/dev/null \
 && chmod -R a+rwX $ANDROID_HOME

# The Gradle version that the wrapper asks for, checked against its SHA-256.
ENV GRADLE_USER_HOME=/opt/gradle
COPY gradlew /tmp/wrapper/
COPY gradle/wrapper /tmp/wrapper/gradle/wrapper
RUN cd /tmp/wrapper && ./gradlew --version && rm -rf /tmp/wrapper && chmod -R a+rwX $GRADLE_USER_HOME

# The mozc files, which the importer downloads from GitHub and checks by hash.
FROM android AS mozc
WORKDIR /src
COPY gradlew *.gradle.kts gradle.properties ./
COPY gradle gradle
COPY app/build.gradle.kts app/
COPY engine/build.gradle.kts engine/
COPY engine/data engine/data
COPY engine/src/main engine/src/main
RUN ./gradlew --no-daemon :engine:buildDictionary

FROM android
COPY --from=mozc /src/.mozc /opt/mozc
RUN chmod -R a+rwX /opt/mozc
