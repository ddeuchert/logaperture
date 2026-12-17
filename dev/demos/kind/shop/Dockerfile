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

# The fleet demos' shop (doc/specs/demo-recordings.md F2): the sample's DemoShop in a plain JVM, with the agent, and
# logctl on the PATH for --target and for a direct change on a managed instance. A JDK, not a JRE: logctl attaches.
FROM eclipse-temurin:21-jdk
COPY logaperture-agent.jar logaperture-cli.jar /opt/logaperture/lib/
COPY logctl /usr/local/bin/logctl
COPY classes/ /app/classes/
COPY lib/ /app/lib/
COPY logging.properties /app/
WORKDIR /app
