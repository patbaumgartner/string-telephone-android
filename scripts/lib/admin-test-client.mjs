import assert from "node:assert/strict";

export class AdminTestClient {
  constructor(base) { this.base = base; this.cookie = ""; this.csrf = ""; }
  async send(path, options = {}) {
    const response = await fetch(`${this.base}${path}`, {
      ...options, redirect: "manual",
      headers: { Cookie: this.cookie, ...(this.csrf ? { "X-CSRF-TOKEN": this.csrf } : {}), ...options.headers },
    });
    const cookie = response.headers.getSetCookie().find(value => value.startsWith("JSESSIONID="));
    if (cookie) this.cookie = cookie.split(";")[0];
    return response;
  }
  async login() {
    const pageResponse = await this.send("/admin/login");
    const page = await pageResponse.text();
    const csrfMatch = page.match(/name="_csrf"[^>]*value="([^"]+)"/);
    if (!csrfMatch) {
      throw new Error(
        `${this.base}/admin/login returned status ${pageResponse.status} without a CSRF token. ` +
          "Check ADMIN_BASE: it must be the scheme://host[:port] origin of the operator router, " +
          "without an /admin path suffix.",
      );
    }
    this.csrf = csrfMatch[1];
    const response = await this.send("/admin/login", {
      method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({ username: process.env.ADMIN_USERNAME, password: process.env.ADMIN_PASSWORD, _csrf: this.csrf }),
    });
    // Spring Security redirects a successful form login with 302; Spring Boot 4 /
    // Spring Security 7 answer 303 See Other. Both are success here; only a
    // Location carrying "error" (the failureUrl) means rejection.
    assert.ok(response.status === 302 || response.status === 303, `Unexpected login status ${response.status}`);
    assert.ok(!(response.headers.get("location") ?? "").includes("error"), "Admin sign-in was rejected");
    const home = await this.send("/admin/");
    assert.equal(home.status, 200);
    const homeCsrf = (await home.text()).match(/name="_csrf"[^>]*value="([^"]+)"/);
    assert.ok(homeCsrf, "Administration page did not return a CSRF token after sign-in");
    this.csrf = homeCsrf[1];
  }
  async request(action, body) {
    const response = await this.send(`/v1/admin/${action}`, body === undefined ? {} : {
      method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
    });
    assert.ok(response.ok, `Admin ${action} failed: ${response.status} ${await response.clone().text()}`);
    return response.json();
  }
}
