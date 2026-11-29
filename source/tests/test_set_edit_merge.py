import unittest

from src.utils.set_edit_merge import MergeCancelled, merge_editor_draft


def card(card_id, word, definition):
    return {"id": card_id, "word": word, "definition": definition}


def editor_state(cards, title="Set", description=""):
    return {"set": {"title": title, "description": description}, "cards": cards}


class SetEditMergeTests(unittest.TestCase):
    def test_merge_keeps_remote_additions_and_local_draft(self):
        apple = card("a", "apple", "fruit")
        edited_apple = card("a", "apple", "ripe fruit")
        pear = card("b", "pear", "fruit")
        half_written = card(None, "banana", "")

        merged = merge_editor_draft(
            editor_state([apple]),
            editor_state([edited_apple, half_written], title="My set"),
            editor_state([apple, pear], description="Saved elsewhere"),
            lambda *_: self.fail("Independent edits should merge without a prompt"),
        )

        self.assertEqual(merged, editor_state([edited_apple, pear, half_written], "My set", "Saved elsewhere"))

    def test_conflicting_deletion_keeps_latest_edit_when_selected(self):
        original = editor_state([card("a", "apple", "fruit")])
        latest = editor_state([card("a", "apple", "edited elsewhere")])
        merged = merge_editor_draft(original, editor_state([]), latest, lambda _, draft, saved: saved)
        self.assertEqual(merged, latest)

    def test_new_card_already_committed_does_not_duplicate_after_retry(self):
        pending = {**card(None, "pear", "fruit"), "new_id": "b"}
        saved = card("b", "pear", "fruit")
        merged = merge_editor_draft(
            editor_state([]), editor_state([pending]), editor_state([saved]),
            lambda *_: self.fail("A matching committed card should merge without a prompt"),
        )
        self.assertEqual(merged, editor_state([saved]))

    def test_conflicting_remote_deletion_can_restore_local_edit_with_new_id(self):
        original = editor_state([card("a", "apple", "fruit")])
        draft = editor_state([card("a", "apple", "my edit")])
        merged = merge_editor_draft(original, draft, editor_state([]), lambda _, mine, saved: mine)
        self.assertEqual(merged, editor_state([card(None, "apple", "my edit")]))

    def test_cancelled_review_leaves_the_draft_intact(self):
        def cancel(*_):
            raise MergeCancelled

        original = editor_state([card("a", "apple", "fruit")])
        draft = editor_state([card("a", "apple", "my edit")])
        latest = editor_state([card("a", "apple", "edited elsewhere")])
        with self.assertRaises(MergeCancelled):
            merge_editor_draft(original, draft, latest, cancel)
        self.assertEqual(draft, editor_state([card("a", "apple", "my edit")]))
