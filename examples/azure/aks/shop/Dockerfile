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

# The shop, with the agent jar where the guide's example has it. Built by env.sh from the files setup.sh made.
FROM eclipse-temurin:21-jdk
COPY logaperture-agent.jar /opt/logaperture/lib/
COPY app/ /app/app/
COPY lib/ /app/lib/
COPY quarkus/ /app/quarkus/
COPY quarkus-run.jar /app/
WORKDIR /app
