# Splunk HTTP Event Collector (`splunk-hec`)

The `splunk-hec` payload format sends Keycloak events to a Splunk [HTTP Event Collector](https://help.splunk.com/en/splunk-enterprise/get-started/get-data-in/9.4/get-data-with-http-event-collector/format-events-for-http-event-collector) (HEC) `/services/collector/event` endpoint. Each event is an HEC event envelope with `time`, `host`, `source`, `sourcetype` and `index` metadata, and the Keycloak event as a flat JSON object under `event`. Because it uses the HEC protocol, it also works with other products that accept HEC requests (see [Other HEC-compatible receivers](#other-hec-compatible-receivers)).

See [Webhook payload formats](../webhook-payload-formats.md) for how formats and the `headers` auth type work in general.

## Webhooks or OTLP export

A webhook with this format sends the auth and admin events you select straight from Keycloak to the SIEM, one request per event, with best-effort delivery (failed requests are retried with backoff, then dropped). If you need server logs as well as events, or buffered delivery, an OTLP telemetry export that streams logs and events to an OpenTelemetry collector is the better fit, and is configured separately from webhooks.

## Set up Splunk

1. **Enable HEC.** In Splunk Web, go to **Settings** > **Data Inputs** > **HTTP Event Collector** > **Global Settings**, set **All Tokens** to **Enabled**, and keep **Enable SSL** on. Splunk Cloud Platform has HEC enabled already.
2. **Create a token.** Click **New Token**, give it a name, and leave **Enable indexer acknowledgment** off (see [Limits](#limits)). On the next page, optionally set a source type (the format sends its own, see [Options](#options)), and choose the indexes the token may write to and its default index. Copy the token value.
3. **Find the endpoint URL.**

   | Deployment | URL |
   | --- | --- |
   | Splunk Enterprise | `https://<host>:8088/services/collector/event` |
   | Splunk Cloud Platform | `https://http-inputs-<stack>.splunkcloud.com/services/collector/event` |

   Splunk lists the URL forms for each deployment type in [Set up and use HTTP Event Collector](https://help.splunk.com/en/splunk-enterprise/get-started/get-data-in/9.4/get-data-with-http-event-collector/set-up-and-use-http-event-collector-in-splunk-web). Keycloak must trust the certificate the endpoint presents, so a self-signed HEC certificate needs adding to Keycloak's truststore.

## Create the webhook

HEC authenticates with an `Authorization: Splunk <token>` header. Send it with the `headers` auth type, as `config["header.Authorization"]`. `header.*` values are secrets: the API returns them masked.

```
curl -X POST "https://keycloak.example.com/auth/realms/example/webhooks" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "enabled": true,
    "url": "https://splunk.example.com:8088/services/collector/event",
    "eventTypes": ["access.*", "admin.*"],
    "payloadFormat": "splunk-hec",
    "authType": "headers",
    "config": {
      "header.Authorization": "Splunk 11111111-2222-3333-4444-555555555555",
      "index": "keycloak",
      "sourcetype": "keycloak:event"
    }
  }'
```

To send every realm's events from one server-wide webhook instead, use the catch-all webhook:

```
WEBHOOK_URI=https://splunk.example.com:8088/services/collector/event
WEBHOOK_FORMAT=splunk-hec
WEBHOOK_AUTH_TYPE=headers
WEBHOOK_CONFIG={"header.Authorization":"Splunk <token>","index":"keycloak"}
```

### Options

| `config` key | Default | Description |
| --- | --- | --- |
| `sourcetype` | `keycloak:event` | The `sourcetype` metadata |
| `source` | `keycloak` | The `source` metadata |
| `index` | | The index to write to. When empty it is left out, and Splunk uses the token's default index. It must be one of the token's allowed indexes, or Splunk answers `400`. |
| `host` | | The `host` metadata. When empty it is left out, and the receiver sets it. |
| `bodyFormat` | `stacked` | `stacked` writes event envelopes one after the other, which is HEC's batch protocol. `array` wraps them in a JSON array, for receivers that require one. Splunk accepts both. |

Creating or updating a webhook returns `400` if `index` isn't a valid Splunk index name or `bodyFormat` isn't `stacked` or `array`.

There is no separate token option: the token goes in `header.Authorization`, so it is masked like every other `header.*` value and the format doesn't need to handle a secret.

## The events

Each request carries one event envelope:

| Key | Contents |
| --- | --- |
| `time` | When the event happened, in epoch seconds with a millisecond fraction (HEC's default time format), e.g. `1794836612.105` |
| `host`, `source`, `sourcetype`, `index` | From the options above |
| `event` | The Keycloak event (below) |

The `event` object uses the field names of the keycloak-events default payload:

| Field | Contents |
| --- | --- |
| `id`, `uid` | The event id, and the unique id of this send |
| `type` | The keycloak-events type, e.g. `access.LOGIN` or `admin.USER-CREATE` |
| `eventName` | The type as Keycloak names it: `LOGIN`, `LOGIN_ERROR`, ... for user events; `CREATE`, `UPDATE`, ... for admin events |
| `category` | `user`, `admin`, or the prefix of a custom event type |
| `outcome` | `success`, or `failure` when the event has an error |
| `realmId`, `realmName` | The realm |
| `clientId` | The client the event came through. For admin events, the client the admin used. |
| `userId`, `username` | The user the event is about. For admin events, the admin who made the change. |
| `sessionId`, `ipAddress` | The user session and client IP address |
| `error` | The error, e.g. `invalid_user_credentials`, when there is one |
| `operationType`, `resourceType`, `resourcePath`, `authRealm` | Admin events only: the operation, the changed resource, and the realm the admin authenticated in |
| `details` | The event details, as an object |

A failed login:

```json
{
  "time": 1794836612.105,
  "source": "keycloak",
  "sourcetype": "keycloak:event",
  "index": "keycloak",
  "event": {
    "id": "9abdf8a9-baac-4945-b7a8-004309d313d3",
    "uid": "3f4cfa7c-8a50-4ceb-98b0-378bd97dbf2f",
    "type": "access.LOGIN_ERROR",
    "eventName": "LOGIN_ERROR",
    "category": "user",
    "outcome": "failure",
    "realmId": "ce09554b-70dd-4726-8244-a20cd8f2d869",
    "realmName": "example",
    "clientId": "account-console",
    "userId": "fe94cd42-324d-4e69-adff-480bae053351",
    "username": "jdoe",
    "ipAddress": "192.0.2.10",
    "error": "invalid_user_credentials",
    "details": { "auth_method": "openid-connect", "auth_type": "code", "username": "jdoe" }
  }
}
```

The format can put several envelopes in one request, stacked (`{...}{...}`, separated by newlines) or as a JSON array with `bodyFormat: array`. Webhooks currently send one event per request, so a request body is a single JSON object, or an array of one with `bodyFormat: array`.

## Example searches

Splunk extracts the JSON fields of `event` at search time.

| What | Search |
| --- | --- |
| All Keycloak events | `index=keycloak sourcetype="keycloak:event"` |
| Failed logins | `index=keycloak sourcetype="keycloak:event" eventName=LOGIN_ERROR` |
| Failed logins by user and IP | `index=keycloak sourcetype="keycloak:event" outcome=failure \| stats count by username, ipAddress` |
| Admin changes to users | `index=keycloak sourcetype="keycloak:event" category=admin resourceType=USER` |
| One realm | `index=keycloak sourcetype="keycloak:event" realmName=example` |

## Retries

| Response | What happens |
| --- | --- |
| `200` | Sent |
| `400` | Not retried: invalid data format, an index the token can't write to, or indexer acknowledgment is on for the token |
| `401`, `403` | Not retried: a missing, invalid or disabled token |
| `413` | Not retried: the request is larger than HEC's `max_content_length` |
| `408`, `429`, `5xx` (including `503` server busy), network errors | Retried with backoff |

## Limits

- Each request carries one event unless the webhook turns on [batching](../webhooks.md#batching), which sends up to 100 events per request. A batch HEC answers with `413` (over its `max_content_length`) is sent again as two halves. Set `batch.maxBytes` below your `max_content_length` to avoid the extra request.
- Indexer acknowledgment is not supported: with it on, HEC requires an `X-Splunk-Request-Channel` header and answers `400` without one, and the webhook doesn't poll for acknowledgments. Leave it off for the token.
- Only the `/services/collector/event` endpoint is supported. The `/services/collector/raw` endpoint indexes the body as raw text, envelope included.

## Other HEC-compatible receivers

Products that implement the HEC protocol accept the same requests: use their HEC URL and token in place of Splunk's. For example, Huntress Managed SIEM documents a Splunk-compatible HEC at `https://hec.huntress.io/services/collector` (also `/services/collector/event`), on port 443 with token authentication. Its documentation describes the body as a JSON-formatted array with `event` as the top object, so use `bodyFormat: array` for it, and for any receiver that rejects a single JSON object.

## Troubleshooting

Enable [logging of webhook send attempts](../webhooks.md#logging-webhook-send-attempts) to see each response status. HEC's response body has a `code` and `text` that say what went wrong.

| Symptom | Check |
| --- | --- |
| `401` or `403` | `header.Authorization` is `Splunk <token>` (with the `Splunk ` prefix, not `Bearer `), and the token is enabled. |
| `400` "Incorrect index" | `index` is one of the token's allowed indexes. |
| `400` "Data channel is missing" | Indexer acknowledgment is off for the token. |
| `400` "Invalid data format" | The URL ends in `/services/collector/event`, and the receiver accepts the `bodyFormat` in use. |
| Connection or TLS errors | The URL's port (usually `8088` for Splunk Enterprise), and that Keycloak trusts the HEC certificate. |
