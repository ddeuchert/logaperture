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

/**
 * Runs {@link DemoShop} in a plain JVM, for the fleet demo recordings (doc/specs/demo-recordings.md stories 9-11,
 * F2): one instance a pod, logging through SLF4J into {@code java.util.logging}. {@code DEMO_INSTANCE} names the
 * instance ({@code shop-1}); its number picks the instance's own order numbers, so three instances don't log the
 * same orders.
 */
public final class DemoShopMain {

    private DemoShopMain() {
    }

    public static void main(String[] args) throws InterruptedException {
        String instance = System.getenv().getOrDefault("DEMO_INSTANCE", "shop-0");
        String number = instance.replaceAll("^.*?(\\d+)$", "$1");
        if (System.getProperty("demo.shop.firstOrder") == null && number.matches("\\d+")) {
            System.setProperty("demo.shop.firstOrder", Integer.toString(10_421 + 1_000 * Integer.parseInt(number)));
        }
        DemoShop.INSTANCE.start();
        Thread.currentThread().join();
    }
}
