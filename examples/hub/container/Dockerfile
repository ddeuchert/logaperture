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
# An example image for LogAperture Hub (https://logaperture.org/fleets/set-up-a-hub-on-aks/).
# LogAperture publishes no image: build your own, from the release zip, and
# push it to your registry. From the unpacked release folder:
#
#   docker build -f examples/hub/container/Dockerfile -t <registry>/logaperture-hub:<version> .
#
# A JDK, not a JRE: logctl runs in the same container, through kubectl exec,
# and attaches to the hub. Pin the base image by digest in your own build.
FROM eclipse-temurin:21-jdk

RUN groupadd --system --gid 10001 logaperture-hub \
    && useradd --system --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent \
        --shell /usr/sbin/nologin logaperture-hub

COPY bin/logaperture-hub bin/logctl /opt/logaperture/bin/
COPY lib/ /opt/logaperture/lib/
COPY LICENSE /opt/logaperture/
ENV PATH=/opt/logaperture/bin:$PATH

USER 10001:10001
EXPOSE 8443
# The launcher execs the JVM, so it runs as PID 1 and gets the stop signal.
ENTRYPOINT ["/opt/logaperture/bin/logaperture-hub", "--config", "/etc/logaperture-hub/config/hub.conf"]
