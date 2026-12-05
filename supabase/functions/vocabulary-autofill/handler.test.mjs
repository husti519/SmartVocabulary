import assert from "node:assert/strict";
import test from "node:test";
import { createAutofillHandler } from "./handler.ts";

const project = "https://example.supabase.co";
const key = "AIza_example_gemini_key_only_for_tests";
const definition = "#동사\n1. 이해하다\n\n#발음 [ stænd ]";

function request(body, user = "A") {
    return new Request(project + "/functions/v1/vocabulary-autofill", {
        method: "POST",
        headers: {
            Authorization: "Bearer test-session-" + user,
            apikey: "sb_publishable_test",
            "Content-Type": "application/json",
        },
        body: JSON.stringify(body),
    });
}

function result() {
    return Response.json({
        candidates: [{
            finishReason: "STOP",
            content: { parts: [{ thought: true, text: "ignored" }, { text: JSON.stringify({ formatted_definition: definition }) }] },
        }],
    });
}

test("checks the Supabase session and sends the caller's key only to Gemini", async () => {
    let calls = 0;
    const handler = createAutofillHandler(project, async (url, options) => {
        calls++;
        if (url === project + "/auth/v1/user") {
            assert.deepEqual(options.headers, { Authorization: "Bearer test-session-A", apikey: "sb_publishable_test" });
            return Response.json({ id: "account-a" });
        }
        assert.match(url, /^https:\/\/generativelanguage\.googleapis\.com\/.+:generateContent$/);
        assert.equal(options.headers["x-goog-api-key"], key);
        assert.equal(options.headers.Authorization, undefined);
        const payload = JSON.parse(options.body);
        assert.equal(payload.contents[0].parts[0].text, "stand for");
        assert.equal(payload.generationConfig.responseJsonSchema.required[0], "formatted_definition");
        assert.ok(!options.body.includes(key));
        return result();
    });
    const response = await handler(request({ word: " stand for ", gemini_api_key: key }));
    assert.equal(response.status, 200);
    assert.equal(response.headers.get("cache-control"), "no-store");
    assert.deepEqual(await response.json(), { formatted_definition: definition });
    assert.equal(calls, 2);
});

test("a rejected session never reaches Gemini", async () => {
    const handler = createAutofillHandler(project, async (url) => {
        assert.equal(url, project + "/auth/v1/user");
        return new Response(null, { status: 401 });
    });
    const response = await handler(request({ word: "apple", gemini_api_key: key }));
    assert.equal(response.status, 401);
    assert.deepEqual(await response.json(), { error: "sign_in_required" });
});

test("rejects a missing key without substituting a shared key", async () => {
    const handler = createAutofillHandler(project, async () => assert.fail("unexpected external request"));
    assert.equal((await handler(request({ word: "apple" }))).status, 422);
    assert.equal((await handler(request({ word: "apple", gemini_api_key: "sb_secret_example_only_for_tests" }))).status, 422);
    assert.equal((await handler(request({ word: "a".repeat(5000), gemini_api_key: key }))).status, 400);
});

test("sanitizes upstream key failures and rejects incomplete Gemini responses", async () => {
    const handlers = [
        createAutofillHandler(project, async (url) => url.startsWith(project)
            ? Response.json({ id: "account-a" })
            : Response.json({ error: { message: key, details: [{ reason: "API_KEY_INVALID" }] } }, { status: 400 })),
        createAutofillHandler(project, async (url) => url.startsWith(project)
            ? Response.json({ id: "account-a" })
            : Response.json({ candidates: [{ finishReason: "MAX_TOKENS" }] })),
    ];
    const rejected = await handlers[0](request({ word: "apple", gemini_api_key: key }));
    assert.equal(rejected.status, 422);
    assert.deepEqual(await rejected.json(), { error: "invalid_gemini_key" });
    const incomplete = await handlers[1](request({ word: "apple", gemini_api_key: key }));
    assert.equal(incomplete.status, 502);
    assert.deepEqual(await incomplete.json(), { error: "no_definition" });
});

test("applies its instance limit to the authenticated account only", async () => {
    let time = 0;
    const handler = createAutofillHandler(project, async (url, options) => url.startsWith(project)
        ? Response.json({ id: options.headers.Authorization })
        : result(), () => time);
    const entry = { word: "apple", gemini_api_key: key };
    for (let count = 0; count < 12; count++) assert.equal((await handler(request(entry))).status, 200);
    assert.equal((await handler(request(entry))).status, 429);
    assert.equal((await handler(request(entry, "B"))).status, 200);
    time += 60_000;
    assert.equal((await handler(request(entry))).status, 200);
});
