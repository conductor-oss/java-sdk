/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package orders;

/** The data the workflow and its tasks pass around. */
public final class Orders {

    private Orders() {}

    /** {@code address} may be left out, and given while the order waits for it. */
    public record OrderRequest(String item, int quantity, String address) {}

    public record AddressChange(String address) {}

    /** Where an order is: what {@link OrderWorkflow#state} answers. */
    public record OrderState(String stage, String address) {}

    public record Reservation(String id, String item, int quantity) {}

    public record Receipt(String id, double amount) {}

    public record OrderResult(String reservation, String receipt, double amount, String tracking, String address) {}
}
