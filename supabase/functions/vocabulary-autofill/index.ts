import { createAutofillHandler } from "./handler.ts";

Deno.serve(createAutofillHandler(Deno.env.get("SUPABASE_URL") ?? ""));
