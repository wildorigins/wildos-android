# Builds the Android app, and runs it in an emulator for tools/e2e.sh.
FROM eclipse-temurin:17-jdk
ENV ANDROID_HOME=/opt/android
RUN apt-get update -qq && apt-get install -y -qq unzip curl socat libpulse0 libgl1 libnss3 libxcomposite1 libxcursor1 libxi6 libxtst6 libasound2t64 libxkbfile1 libxkbcommon-x11-0 libxdamage1 libxcb-cursor0 >/dev/null && rm -rf /var/lib/apt/lists/*
RUN mkdir -p $ANDROID_HOME/cmdline-tools && cd /tmp \
 && curl -fsSLo tools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip \
 && unzip -q tools.zip && mv cmdline-tools $ANDROID_HOME/cmdline-tools/latest && rm tools.zip
ENV PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator
RUN yes | sdkmanager --licenses >/dev/null && sdkmanager "platforms;android-37.0" "build-tools;37.0.0" "platform-tools" >/dev/null
RUN curl -fsSLo /tmp/gradle.zip https://services.gradle.org/distributions/gradle-9.8.2-bin.zip && unzip -q /tmp/gradle.zip -d /opt && rm /tmp/gradle.zip
ENV PATH=$PATH:/opt/gradle-9.8.2/bin
RUN sdkmanager "emulator" "system-images;android-36;google_apis;x86_64" >/dev/null
WORKDIR /work
