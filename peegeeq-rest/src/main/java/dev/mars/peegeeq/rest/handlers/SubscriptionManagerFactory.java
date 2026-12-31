/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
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

package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.api.subscription.SubscriptionService;
import io.vertx.ext.web.handler.HttpException;

/**
 * Resolves the current subscription service. The database manager owns the service
 * and its pool for the lifetime of one attached setup.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-12-05
 * @version 1.0
 */
public class SubscriptionManagerFactory {

    private final DatabaseSetupService setupService;

    public SubscriptionManagerFactory(DatabaseSetupService setupService) {
        this.setupService = setupService;
    }

    /**
     * Gets or creates a SubscriptionService for the given setup.
     *
     * @param setupId The setup ID
     * @return SubscriptionService instance for this setup
     * @throws HttpException 404 if setup not found or not ready
     */
    public SubscriptionService getManager(String setupId) {
        SubscriptionService service = setupService.getSubscriptionServiceForSetup(setupId);
        if (service == null) {
            throw new HttpException(404, "Setup not found or not ready: " + setupId);
        }
        return service;
    }
}
