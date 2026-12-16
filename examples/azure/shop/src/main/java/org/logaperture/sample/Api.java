/*
 * Copyright 2026 David Deuchert
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.logaperture.sample;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;

/**
 * The WildFly sample's endpoints (logaperture-sample-war: /log, /timer, /demo) on Quarkus, over the same worker classes.
 * New here: every answer starts with the instance that gave it, and all=true runs the request on every instance.
 */
@Path("/")
public class Api {
    @Inject
    Everywhere everywhere;

    @GET
    public Response who() {
        return answer(new Commands.Result(200, "up " + java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000 + " s\n"));
    }

    @GET @Path("log")
    public Response log(@QueryParam("logger") String logger, @QueryParam("message") String message, @QueryParam("level") String level,
            @QueryParam("implementation") String implementation, @QueryParam("exception") String exception, @QueryParam("all") boolean all) {
        return answer(all ? everywhere.send("log", logger, message, level, implementation, exception)
                : Commands.log(logger, message, level, implementation, exception));
    }

    @GET @Path("timer/status")
    public Response timerStatus() { return answer(Commands.timer("status", null, false)); }

    @POST @Path("timer/{action}")
    public Response timer(@PathParam("action") String action, @QueryParam("periodMs") Long periodMs, @QueryParam("restart") boolean restart,
            @QueryParam("all") boolean all) {
        return answer(all ? everywhere.send("timer", action, periodMs == null ? null : periodMs.toString(), "" + restart)
                : Commands.timer(action, periodMs, restart));
    }

    @GET @Path("demo/status")
    public Response demoStatus() { return answer(Commands.demo("status")); }

    @POST @Path("demo/{action: .+}")
    public Response demo(@PathParam("action") String action, @QueryParam("all") boolean all) {
        return answer(all ? everywhere.send("demo", action) : Commands.demo(action));
    }

    /** For Everywhere, from another pod: runs one command line here. */
    @POST @Path("run")
    public String run(String line) {
        Everywhere.run(line);
        return Commands.NODE + "\n";
    }

    private static Response answer(Commands.Result r) {
        return Response.status(r.status()).type("text/plain; charset=UTF-8").entity("instance: " + Commands.NODE + "\n" + r.text()).build();
    }
}
