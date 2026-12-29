#!/usr/bin/env python3

import copy
import json
import re
import threading
import urllib.parse
import uuid

LOCK = threading.Lock()

INVOICES = {
    "good": {
        "supplier": "Acme Supplies", "invoiceNumber": "INV-1001", "poNumber": "PO-501", "currency": "USD",
        "lineItems": [
            {"description": "Office chairs", "quantity": 2, "unitPrice": 120, "amount": 240},
            {"description": "Delivery", "quantity": 1, "unitPrice": 60, "amount": 60},
        ],
        "total": 300,
    },
    "mismatch": {
        "supplier": "Globex", "invoiceNumber": "INV-2002", "poNumber": "PO-502", "currency": "USD",
        "lineItems": [
            {"description": "Laptops", "quantity": 3, "unitPrice": 150, "amount": 450},
        ],
        "total": 450,
    },
    "blurry": {
        "supplier": "Initech", "invoiceNumber": "INV-3003", "poNumber": "PO-503", "currency": "USD",
        "lineItems": [
            {"description": "Printer paper", "quantity": 10, "unitPrice": 15, "amount": 150},
            {"description": "Toner", "quantity": 1, "unitPrice": 30, "amount": 30},
        ],
        "total": 810,  # 180 misread: never fixed
    },
    "smudged": {
        "supplier": "Umbrella Corp", "invoiceNumber": "INV-4004", "poNumber": "PO-504", "currency": "USD",
        "lineItems": [
            {"description": "Lab coats", "quantity": 4, "unitPrice": 25, "amount": 100},
            {"description": "Gloves", "quantity": 2, "unitPrice": 10, "amount": 20},
        ],
        "total": 120,
    },
}
SMUDGED_TOTAL = 170  # what the model reads for "smudged" until the prompt says what was wrong

PURCHASE_ORDERS = {
    "PO-501": {"poNumber": "PO-501", "supplier": "Acme Supplies", "amount": 300, "currency": "USD", "status": "OPEN"},
    "PO-502": {"poNumber": "PO-502", "supplier": "Globex", "amount": 400, "currency": "USD", "status": "OPEN"},
    "PO-503": {"poNumber": "PO-503", "supplier": "Initech", "amount": 180, "currency": "USD", "status": "OPEN"},
    "PO-504": {"poNumber": "PO-504", "supplier": "Umbrella Corp", "amount": 120, "currency": "USD", "status": "OPEN"},
}

PAYMENTS = {}  # Idempotency-Key -> the payment made for it


def extract_invoice(prompt):
    """The JSON that model invoice-extractor answers for the invoice whose URL is in the prompt."""
    asked = re.split(r"\s*Formatting instruction:", prompt)[0]  # the server's JSON instruction follows
    url = re.search(r"https?://\S+", asked)
    name = url.group(0).lower() if url else ""
    case = next((c for c in INVOICES if c in name), "good")
    invoice = copy.deepcopy(INVOICES[case])
    if case == "smudged" and "error" not in asked.lower():
        invoice["total"] = SMUDGED_TOTAL
    added = sum(item["amount"] for item in invoice["lineItems"])
    print(f"[invoice-extractor] {case}: {invoice['invoiceNumber']} total {invoice['total']}, "
          f"line items add up to {added}", flush=True)
    return json.dumps(invoice)


def invoice_get(path):
    """(status, body) for a GET to the ERP, or None."""
    match = re.fullmatch(r"/erp/po/([^/]+)/?", urllib.parse.urlsplit(path).path)
    if not match:
        return None
    order = PURCHASE_ORDERS.get(urllib.parse.unquote(match.group(1)))
    return (200, order) if order else (404, {"error": f"no purchase order {match.group(1)}"})


def payment_problems(req, key):
    """What is wrong with a payment request: empty when nothing is."""
    if not isinstance(req, dict):
        return ["the body is not a JSON object"]
    problems = [f"{field} is missing" for field in ("invoiceNumber", "supplier", "amount") if req.get(field) in (None, "")]
    amount = req.get("amount")
    if amount is not None and (isinstance(amount, bool) or not isinstance(amount, (int, float))):
        problems.append("amount is not a number")
    if not key:
        problems.append("the Idempotency-Key header is missing")
    return problems


def invoice_post(path, req, headers):
    """(status, body) for a POST to the ERP, or None."""
    if urllib.parse.urlsplit(path).path.rstrip("/") != "/erp/payments":
        return None
    key = headers.get("Idempotency-Key")
    problems = payment_problems(req, key)
    if problems:
        return 400, {"error": "; ".join(problems)}
    with LOCK:
        payment = PAYMENTS.get(key)
        repeated = payment is not None
        if not repeated:
            payment = {"paymentId": f"PAY-{uuid.uuid4().hex[:8].upper()}", "invoiceNumber": req["invoiceNumber"],
                       "supplier": req["supplier"], "amount": req["amount"], "status": "PAID"}
            PAYMENTS[key] = payment
    print(f"[erp] payment {payment['paymentId']} for {payment['invoiceNumber']}"
          + (" (repeated key: not paid again)" if repeated else ""), flush=True)
    return (200 if repeated else 201), payment
