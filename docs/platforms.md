# Platforms

Setup for the sources that are shipped for a particular platform. Each needs its
[variables](../README.md#sources), at least the secret, the product number and the product map. A source is served at
`/webhooks/<source>`, behind HTTPS. [Operating the Gateway](operations.md) shows how to watch what it does.

A product map points each product at a NetLicensing license template, and the Gateway creates one license per unit. Keep
in mind:

- **Subscription templates:** three units give one licensee three periods of time, one after the other, not three seats.
- **Rental templates** (`TIMEVOLUME` of the Rental model) do not work: NetLicensing wants a `parentFeature`, which the
  shipped sources do not send.
- **One e-mail, two customers:** an e-mail can be the alias of one licensee only. The licenses of the second customer
  wait until you have decided in NetLicensing who keeps it.

The files were checked against the platforms' published documentation, API specifications and, for WooCommerce, source
code. They were tested with made-up samples, **not against a live account**: try yours with a test account first.

## Chargebee

In Chargebee, add a webhook with:

- URL `https://your-host/webhooks/chargebee`
- "Protect webhook URL with basic authentication" on. Set `CHARGEBEE_WEBHOOK_AUTH` to the header this makes, `Basic `
  and the base64 of `user:password`: `echo "Basic $(printf '%s' 'user:password' | base64 | tr -d '\n')"`, with a long
  random password
- events `payment_succeeded` and `payment_refunded`

What happens:

- The licensee number is the customer id of the invoice, its alias the customer's e-mail.
- A product is the id of the item price, plan or addon. Each paid invoice creates licenses
  `cb-<invoice>-<line item>-<n>`. Metered lines create none. Use time-limited templates for subscriptions, as each
  renewal adds licenses.
- A credit note that covers the whole invoice and has been refunded deactivates the invoice's licenses.

Known limits. Change these licenses by hand:

- An invoice for a change in the middle of a term creates licenses too, and a change of plan leaves the licenses of the
  old plan active.
- A partial refund changes nothing, also if several add up to the whole invoice.
- Refunds made at your payment gateway do not reach Chargebee. Chargebacks and payments that fail late change nothing.
- An invoice settled without a payment, by credits or a full discount, may send no `payment_succeeded`.

## FastSpring

In FastSpring, add a webhook with:

- URL `https://your-host/webhooks/fastspring`
- an HMAC SHA256 secret (the same value as `FASTSPRING_WEBHOOK_SECRET`)
- **webhook expansion on**, and personal data included, without which there is no e-mail alias
- events `order.completed`, `subscription.charge.completed`, `return.created`, `chargeback.created`

What happens:

- The licensee number is the FastSpring account id, its alias the buyer's e-mail. Your application validates with
  either; no license key is sent at checkout.
- Buying three of a product creates three licenses, numbered `<order>-<product>-1` to `-3`.
- A renewal creates licenses once per billing period. Trials get no license until the first charge.
- Subscription add-ons are licensed and renewed with their subscription.
- A full refund of an item deactivates its licenses. A partial refund is an amount of money and names no units, and the
  refund of a plan change does not end the subscription: both change nothing.
- A product is its FastSpring product path.
- A charge that FastSpring marks as a plan change creates no license.
- A chargeback deactivates the whole order, as far as its products are still in `FASTSPRING_PRODUCTS`.
- A product that is neither mapped nor ignored fails the event. Add it to the settings and
  [replace the container](operations.md#changing-settings): failed events are then applied again.
- If a buyer's e-mail already belongs to another licensee, the licenses wait until you have decided in NetLicensing
  which licensee keeps it.

Known limits:

- **Partial refunds.** Deactivate these licenses by hand.
- **Changes in the middle of a period.** A plan change creates licenses at the next renewal at the earliest.
- **Other charges in the middle of a period.** Without the marks of a plan change, the Gateway takes a charge for a
  renewal. If a period is already licensed, it creates nothing and the log warns `already claimed by another`. If it
  arrives before the renewal of its period, it is licensed and the renewal is not. If it arrives before the first order,
  both are licensed.
- **Paid trials** get no license until the first charge after the trial.
- **A period that is paid again, or a renewal that failed.** A period can stay without a license, and `gateway status`
  shows nothing: see [One license per billing period](mapping-format.md#one-license-per-billing-period).
- **A refund of such a charge** is reported as `purchase not found`, as there is no license to take back. You can
  [dismiss](operations.md#commands) it.
- **Co-term subscriptions** are not supported: a renewal can be taken for a period that is already licensed.

## Shopify

Subscribe your Shopify app to the topics `orders/paid` and `refunds/create`, format JSON, without `include_fields`,
with the URL `https://your-host/webhooks/shopify`. The app needs to read orders and access to the customer's e-mail.
`SHOPIFY_WEBHOOK_SECRET` is the app's client secret. Webhooks made in the store admin are signed too, but Shopify does
not document how: prefer the app, or try the admin's secret first.

What happens:

- The licensee number is the Shopify customer id, its alias the order's e-mail.
- A product is matched by its **SKU**. Each order line creates licenses `shopify-<order>-<line>-<n>`. A line without a
  SKU gets no license, and nothing is reported.
- A refund deactivates as many licenses as items were returned.

Known limits:

- An order without a customer, as point of sale can create, fails and is reported.
- A refund of money without returned items changes nothing. So does an order cancelled with "Refund later", until it
  is refunded.
- Editing an order after payment changes no license, and neither does a chargeback. Change these licenses by hand.
- Shopify retries 8 times within 4 hours and then removes webhooks that keep failing. Check yours after an outage.

## WooCommerce

In WooCommerce, under Settings, Advanced, Webhooks, add one webhook with:

- topic **Order updated**, status Active
- delivery URL `https://your-host/webhooks/woocommerce`
- API version **WP REST API Integration v3**
- a long secret of letters and digits (the same value as `WOOCOMMERCE_WEBHOOK_SECRET`)

The user who creates the webhook must keep access to orders. WordPress delivers to public addresses on the ports 80, 443
and 8080 only.

When you save it, WooCommerce sends an unsigned test call. The Gateway rejects it, as it accepts nothing unverified,
and WooCommerce shows `Delivery URL returned response code: 401`. The webhook is saved, and this call does not count as
a failed delivery.

What happens:

- The licensee number is `woo-<customer id>`, its alias the billing e-mail.
- A product is matched by its **SKU**. An order that reaches `completed` creates licenses `woo-<order>-<line>-<n>`. A
  line without a SKU gets no license, and nothing is reported.
- An order that reaches `refunded`, or is `cancelled` after it was completed, deactivates them all. An order cancelled
  before it was completed can still be paid, and is then licensed.

Known limits:

- **Switch guest checkout off** for licensed products: a guest order fails and is reported. Give the order a customer
  and save it.
- A partial refund changes nothing. Deactivate these licenses by hand. After a partial refund before completion, all
  units are licensed.
- An order that was refunded and is completed again stays deactivated. A completed order set back to another status,
  such as `failed`, or moved to the trash keeps its licenses.
- WooCommerce does not send a failed delivery again, and disables a webhook after the seventh failure in a row. Then
  activate it again and save the affected orders.
