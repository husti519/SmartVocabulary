class MergeCancelled(Exception):
    """The user chose to keep the current draft open."""


def merge_editor_draft(original, draft, latest, choose):
    """Merge independent edits and ask the user to resolve overlapping changes."""
    def merge_value(label, original_value, draft_value, latest_value):
        if draft_value == original_value:
            return latest_value
        if latest_value == original_value or draft_value == latest_value:
            return draft_value
        return choose(label, draft_value, latest_value)

    def card_text(card):
        if card is not None:
            return card.get("word") or "", card.get("definition") or ""
        return None

    fields = {
        field: merge_value(
            label, original["set"].get(field) or "", draft["set"][field], latest["set"].get(field) or ""
        )
        for field, label in (("title", "Study set title"), ("description", "Study set description"))
    }
    original_cards = {card["id"]: card_text(card) for card in original["cards"]}
    draft_cards = {card["id"] or card.get("new_id"): card_text(card) for card in draft["cards"]}
    latest_cards = {card["id"]: card_text(card) for card in latest["cards"]}

    merged_cards = []
    for card_id in dict.fromkeys([*latest_cards, *original_cards]):
        original_text = original_cards.get(card_id)
        draft_text = draft_cards.get(card_id)
        latest_text = latest_cards.get(card_id)
        text = merge_value(f'Card "{(original_text or latest_text)[0]}"', original_text, draft_text, latest_text)
        if text is not None:
            # A deleted card selected from the draft is restored as a new card.
            merged_cards.append({"id": card_id if latest_text is not None else None,
                                 "word": text[0], "definition": text[1]})

    # A new card may already be saved when the client lost the previous response.
    merged_cards.extend(
        card for card in draft["cards"] if card["id"] is None and card.get("new_id") not in latest_cards
    )
    return {"set": fields, "cards": merged_cards}
