import { test as base, expect, type Page } from "@playwright/test";
import type { FakeSimulation } from "../src/test/fakeSimulation";

export const test = base.extend({
  page: async ({ page }, use) => {
    const exceptions: string[] = [];
    const backendRequests: string[] = [];
    page.on("pageerror", (error) => exceptions.push(error.message));
    page.on("request", (request) => {
      const path = new URL(request.url()).pathname;
      if (path.startsWith("/api/") || path.startsWith("/actuator/")) {
        backendRequests.push(request.url());
      }
    });
    await use(page);
    expect(exceptions, "Unexpected browser exceptions").toEqual([]);
    expect(backendRequests, "Demo Mode must not call a backend").toEqual([]);
  },
});

/** Answers the requests of a page in Live mode from a server in this process. */
export async function connect(page: Page, server: FakeSimulation) {
  await page.route(/\/(api|actuator)\//, async (route) => {
    const request = route.request();
    const { status, json } = await server.answer(request.method(), request.url(), request.postData());
    await route.fulfill({ status, json });
  });
}

export { expect };
