# keycloak-events

<!-- phasetwo:banner:start - managed by p2-inc/shared-github-actions, edit there -->
[![build](https://img.shields.io/github/actions/workflow/status/p2-inc/keycloak-events/ci.yml?branch=main&label=build)](https://github.com/p2-inc/keycloak-events/actions/workflows/ci.yml) [![Maven Central](https://img.shields.io/maven-central/v/io.phasetwo.keycloak/keycloak-events?label=maven%20central)](https://central.sonatype.com/artifact/io.phasetwo.keycloak/keycloak-events) [![license](https://img.shields.io/badge/license-ELv2-blue)](COPYING) [![docs](https://img.shields.io/badge/docs-phasetwo.io-blue)](https://phasetwo.io/docs/audit-logs/)

📚 [Documentation](https://phasetwo.io/docs/audit-logs/) • 🚀 [Hosted Keycloak](https://dash.phasetwo.io/?utm_source=github&utm_medium=readme&utm_campaign=keycloak-events) • 🤖 [Keycloak Skills](https://github.com/p2-inc/keycloak-skills) • 💬 [Support](mailto:support@phasetwo.io)

> [!TIP]
> **Run this in our cloud, no setup needed.** Phase Two hosts Keycloak with this extension and the rest of ours built in. [Try it free with your own cluster →](https://dash.phasetwo.io/?utm_source=github&utm_medium=readme&utm_campaign=keycloak-events)
>
> **Using a coding agent?** Add the Phase Two Keycloak skills ([launch post](https://phasetwo.io/blog/keycloak-skills-mcp-launch)) to Claude Code, Cursor or Codex so your agent can set up passwordless login, SSO, organizations and clusters for you:
>
> ```sh
> # Install the skills (connects to our hosted MCP server)
> claude plugin marketplace add p2-inc/keycloak-skills
> claude plugin install phasetwo@keycloak-skills
> # Or connect to the MCP server directly
> claude mcp add --transport http keycloak https://mcp.phasetwo.io/mcp
> ```
<!-- phasetwo:banner:end -->

Event listeners and utilities for Keycloak: send events to webhooks and SIEM platforms, run scripts on events, publish your own events, and write events to structured logs.

## What's included

| Feature | What it does | Guide |
| --- | --- | --- |
| Webhooks | Sends user and admin events to HTTP endpoints you subscribe through a REST API, filtered by event type, with signing, retries and optional delivery history | [Webhooks](docs/webhooks.md) |
| Payload formats | Sends webhook events to Microsoft Sentinel, Datadog, Google SecOps and Splunk (or any HEC-compatible receiver) in the shape each platform's ingestion API expects. You can add your own formats. | [Payload formats](docs/webhook-payload-formats.md) |
| Publishing events | A REST endpoint for your application's own events, which are delivered to the same webhooks | [Publishing your own events](docs/publishing-events.md) |
| HTTP sender | Posts every event in a realm to one URL, with optional HMAC signing and retries | [HTTP sender](docs/http-sender.md) |
| Script listener | Runs JavaScript you provide for each event | [Script event listener](docs/script-listener.md) |
| MDC logger event store | Writes events to Keycloak's log as structured fields, in place of the database event store | [MDC logger event store](docs/mdc-logger-event-store.md) |
| User change listener | A base class for running code when a user is added or removed | [User change listener](docs/user-change-listener.md) |
| Email notifications | Emails users about failed sign-ins, credential changes and each use of a recovery code | [Email notifications](#email-notifications) |
| Listener configuration | Per-realm configuration from realm attributes, and several instances of one listener, for these listeners and your own | [Configuring event listeners](docs/configuration.md) |

SIEM guides: [Microsoft Sentinel](docs/payload-formats/azure-sentinel.md), [Datadog](docs/payload-formats/datadog.md), [Google SecOps](docs/payload-formats/google-secops.md), [Splunk HEC](docs/payload-formats/splunk-hec.md).

Google recommends keycloak-events for ingesting Keycloak events into Google Security Operations. See [Collect Keycloak logs](https://docs.cloud.google.com/chronicle/docs/ingestion/default-parsers/keycloak#install_the_webhook_event_listener_extension) in the Google SecOps documentation.

## Quick start

The easiest way to get started is the [Phase Two Keycloak image](https://quay.io/repository/phasetwo/phasetwo-keycloak?tab=tags), which includes the most recent version of this extension. Documentation and examples are in the [phasetwo-containers](https://github.com/p2-inc/phasetwo-containers) repo.

Then, to receive a realm's events at an HTTP endpoint:

1. In the admin console, go to **Realm settings** > **Events** > **Event listeners**, add `ext-event-webhook`, and save.
2. Create a webhook:

   ```
   POST /auth/realms/my-realm/webhooks

   {
     "enabled": true,
     "url": "https://receiver.example.com/keycloak-events",
     "secret": "A3jt6D8lz",
     "eventTypes": ["*"]
   }
   ```

See [Webhooks](docs/webhooks.md) for the rest.

## Installation

To add the extension to your own Keycloak:

1. Download the jar from [Maven Central](https://central.sonatype.com/artifact/io.phasetwo.keycloak/keycloak-events), or build it with `mvn clean install`. The build produces a single jar that includes its dependencies.
2. Put the jar in Keycloak's `providers/` directory.
3. Run `kc.sh build` and restart Keycloak.

Each listener must then be enabled in the realms that use it. See the guide for each feature.

## Outbound HTTP settings

[Webhooks](docs/webhooks.md) (`ext-event-webhook`) and the [HTTP sender](docs/http-sender.md) (`ext-event-http`) send events over HTTP with these rules:

- **Timeouts.** A send fails if the connection takes longer than the connect timeout, or if the receiver stops sending data for longer than the response timeout. [Batched](docs/webhooks.md#batching) webhook requests use `batchHttpTimeout` for both instead.
- **No redirects.** A `3xx` response is a failed send that is not retried, and the redirect is not followed. OAuth2 token requests don't follow redirects either.
- **Destination addresses are checked.** The host is resolved, every address it resolves to is checked, and the connection is made only to a checked address. Loopback (`127.0.0.0/8`, `::1`), link-local (`169.254.0.0/16`, `fe80::/10`), unspecified (`0.0.0.0/8`, `::`), multicast, broadcast and reserved (`240.0.0.0/4`) addresses are always refused, including their IPv4-mapped IPv6 forms. Private-network addresses (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `100.64.0.0/10`, `fc00::/7`) are allowed unless `allow-private-networks` is `false`.
- **Webhook URLs are checked when saved.** Creating or updating a webhook returns `400` if its URL (or its OAuth2 token URL) doesn't use `http` or `https`, doesn't use `https` when `https-only` is on, or has a literal IP address that isn't allowed. Host names are not resolved when a webhook is saved; their addresses are checked when an event is sent.

Each listener reads its own settings, so set them for both if you use both:

| Setting | Default | Description |
| --- | --- | --- |
| `allow-private-networks` | `true` | Allow sending to private-network addresses. Set it to `false` if receivers are always on the public internet. |
| `https-only` | `false` | Refuse `http` URLs |
| `denied-cidrs` | (none) | A comma-separated list of additional IPv4 or IPv6 ranges to refuse, such as `203.0.113.0/24,2001:db8::/32` |
| `connect-timeout-ms` | `5000` | The connect timeout, in milliseconds |
| `response-timeout-ms` | `10000` | The response timeout, in milliseconds: the longest wait for data from the receiver |
| `allow-loopback` | `false` | Allow sending to loopback addresses. For tests and local development only, when the receiver runs on the same host as Keycloak. |

Set them as server options. For webhooks:

```
--spi-events-listener-ext-event-webhook-allow-private-networks=false
--spi-events-listener-ext-event-webhook-https-only=true
--spi-events-listener-ext-event-webhook-denied-cidrs=203.0.113.0/24,2001:db8::/32
```

or as environment variables:

```
KC_SPI_EVENTS_LISTENER_EXT_EVENT_WEBHOOK_ALLOW_PRIVATE_NETWORKS=false
KC_SPI_EVENTS_LISTENER_EXT_EVENT_WEBHOOK_HTTPS_ONLY=true
```

For the HTTP sender, use `ext-event-http` in place of `ext-event-webhook` (`KC_SPI_EVENTS_LISTENER_EXT_EVENT_HTTP_...`). A send refused by these rules is not retried, and the reason is logged.

## Email notifications

The `ext-event-email` listener emails a user, at a verified email address only, about security-relevant events in their account. Add it under **Realm settings** > **Events** > **Event listeners**. Choose what it sends with the realm attribute `_providerConfig.ext-event-email.includedEvents`, a `##`-separated list (see [Configuring event listeners](docs/configuration.md)). When the attribute is blank or missing, it sends `LOGIN_ERROR`, `UPDATE_CREDENTIAL`, `REMOVE_CREDENTIAL` and `RECOVERY_CODE_LOGIN`.

`RECOVERY_CODE_LOGIN` is not a Keycloak event type. It turns on an email for each use of a recovery code:

- **Sign-in with a recovery code**: a successful `LOGIN` whose `credential_type` detail is `recovery-authn-codes`. Other sign-ins send nothing.
- **Account recovery with a recovery code**: the one summary `UPDATE_CREDENTIAL` event of a recovery by the account recovery extension (p2-inc/keycloak-account-recovery), recognized by the details `account_recovery=true` and `reason=account_recovery`. The other events of a recovery (`REMOVE_CREDENTIAL`, `LOGOUT`, `CUSTOM_REQUIRED_ACTION`, `UPDATE_CREDENTIAL_ERROR`) and ordinary credential updates don't send this email. For the summary event, this email replaces the generic "credential updated" email, so the user gets one email, not two. The generic "credential removed" email is also not sent for the `REMOVE_CREDENTIAL` events of a recovery (those with `account_recovery=true` and `reason=account_recovery`), since the recovery email already says the credentials were removed. Removing a credential outside a recovery still sends the generic email, and with `RECOVERY_CODE_LOGIN` off, all of these events get the generic emails as before.

The templates are `event-recovery_code_login.ftl` and `event-account_recovery.ftl` (html and text), with the message keys `eventRecoveryCodeLogin{Subject,Body,BodyHtml}` and `eventAccountRecovery{Subject,Body,BodyHtml}`. An email theme can override them.

To turn the recovery code emails off, list the other events explicitly, for example `LOGIN_ERROR##UPDATE_CREDENTIAL##REMOVE_CREDENTIAL`.

## Compatibility

Keycloak changes its internal APIs often, so each release of this extension supports only the Keycloak version in its `pom.xml`, which is the most recent one at the time of release.

## Contributing

The build enforces Google Java formatting with [Spotless](https://github.com/diffplug/spotless). Run `mvn spotless:apply` before committing, or install the pre-push hook, which checks formatting on every push and fixes it for you to review when the check fails:

```
mvn spotless:install-git-pre-push-hook
```

---

All documentation, source code and other files in this repository are Copyright 2025 Phase Two, Inc.
