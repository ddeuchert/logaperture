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

/** What the REST endpoints do on this instance; {@link Everywhere} runs the same things on every instance. */
final class Commands {
    static final String NODE = System.getenv().getOrDefault("SHOP_NODE", "local");

    private Commands() { }

    record Result(int status, String text) { }

    static Result log(String logger, String message, String level, String implementation, String exception) {
        String name = or(logger, "org.logaperture.log"), text = or(message, "Message");
        try {
            WorkLog.Level l = WorkLog.Level.parse(or(level, "info"));
            WorkLog.Implementation i = WorkLog.Implementation.parse(or(implementation, "slf4j"));
            WorkLog.ExceptionType x = or(exception, "").isEmpty() ? null : WorkLog.ExceptionType.parse(exception);
            var categories = WorkLog.emit(name, text, l, i, x);
            return new Result(200, String.format("logged \"%s\" at %s via %s%s, once per category:%n  %s%n%n"
                    + "raise it on the whole fleet, on the hub's VM:  logctl --fleet shop set logger %s DEBUG for 5m%n",
                    text, l, i, x == null ? "" : " with " + x.exceptionClass().getName(),
                    String.join("\n  ", categories), name));
        } catch (IllegalArgumentException e) {
            return new Result(400, e.getMessage() + "\n");
        }
    }

    static Result timer(String action, Long periodMs, boolean restart) {
        SampleTimer t = SampleTimer.INSTANCE;
        int status = 200;
        String said;
        switch (action) {
            case "start" -> {
                boolean started = t.start(periodMs == null ? SampleTimer.DEFAULT_PERIOD_MS : periodMs, restart);
                status = started ? 200 : 409;
                said = started ? "started" : "already running: pass restart=true to replace it";
            }
            case "stop" -> said = t.stop() ? "stopped" : "was not running";
            case "status" -> said = "status";
            default -> { return new Result(404, "no /timer/" + action + "\n"); }
        }
        return new Result(status, String.format("%s%nrunning: %s%nperiodMs: %d%nticks: %d%nlogger: %s%n",
                said, t.running(), t.periodMs(), t.tickCount(), WorkLog.LOGGER_NAME));
    }

    static Result demo(String action) {
        DemoShop s = DemoShop.INSTANCE;
        String said;
        switch (action) {
            case "start" -> said = s.start() ? "started" : "already running";
            case "stop" -> said = s.stop() ? "stopped" : "was not running";
            case "flood/start" -> said = s.startFlood() ? "flood started" : "already flooding";
            case "flood/stop" -> said = s.stopFlood() ? "flood stopped" : "was not flooding";
            case "retry-storm/start" -> said = s.startRetryStorm() ? "retry storm started" : "already retrying";
            case "retry-storm/stop" -> said = s.stopRetryStorm() ? "retry storm stopped" : "was not retrying";
            case "payment-outage/start" -> said = s.startPaymentOutage() ? "payment outage started" : "already out";
            case "payment-outage/stop" -> said = s.stopPaymentOutage() ? "payment outage stopped" : "was not out";
            case "status" -> said = "status";
            default -> { return new Result(404, "no /demo/" + action + "\n"); }
        }
        return new Result(200, String.format("%s%nrunning: %s%nflooding: %s%nretrying: %s%npayment outage: %s%n",
                said, s.running(), s.flooding(), s.retrying(), s.paymentOutage()));
    }

    private static String or(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
