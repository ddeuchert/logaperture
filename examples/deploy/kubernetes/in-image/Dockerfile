# Copyright 2026 David Deuchert
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# LogAperture in the application's own image (https://logaperture.org/deploy/kubernetes/):
# the agent at /opt/logaperture/lib/logaperture-agent.jar and logctl on the PATH,
# at one version. Copy the two stages into your own Dockerfile, or build this one
# on top of your image:
#
#   docker build --build-arg APP_IMAGE=example.azurecr.io/orders:1.0.0 \
#       --build-arg LOGAPERTURE_VERSION=<version> --build-arg LOGAPERTURE_SHA256=<sha256> \
#       -t example.azurecr.io/orders:1.0.0-logaperture .
#
# LOGAPERTURE_URL takes the zip from elsewhere: a mirror of Maven Central, or the
# GitHub release. The image must have a JDK, not just a JRE, for logctl.
ARG APP_IMAGE=example.azurecr.io/orders:1.0.0

# --8<-- [start:stage]
# Download the release, check it, and keep what an instance needs: the agent and logctl.
FROM alpine:3.21 AS logaperture
ARG LOGAPERTURE_VERSION
ARG LOGAPERTURE_SHA256
ARG LOGAPERTURE_URL=https://repo1.maven.org/maven2/org/logaperture/logaperture/${LOGAPERTURE_VERSION}/logaperture-${LOGAPERTURE_VERSION}.zip
RUN test -n "$LOGAPERTURE_VERSION" -a -n "$LOGAPERTURE_SHA256" \
        || { echo "Set --build-arg LOGAPERTURE_VERSION and LOGAPERTURE_SHA256" >&2; exit 1; } \
    && wget -q -O /tmp/logaperture.zip "$LOGAPERTURE_URL" \
    && echo "$LOGAPERTURE_SHA256  /tmp/logaperture.zip" | sha256sum -c - \
    && unzip -q /tmp/logaperture.zip -d /tmp \
    && mkdir -p /opt/logaperture/bin /opt/logaperture/lib \
    && cd "/tmp/logaperture-$LOGAPERTURE_VERSION" \
    && cp bin/logctl /opt/logaperture/bin/ \
    && cp lib/logaperture-agent.jar lib/logaperture-cli.jar /opt/logaperture/lib/ \
    && cp LICENSE /opt/logaperture/
# --8<-- [end:stage]

FROM ${APP_IMAGE}
# --8<-- [start:app]
COPY --from=logaperture /opt/logaperture /opt/logaperture
ENV PATH=/opt/logaperture/bin:$PATH
# --8<-- [end:app]
