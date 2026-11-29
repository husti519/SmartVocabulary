-- Users table (Extends Supabase Auth)
CREATE TABLE IF NOT EXISTS public.profiles (
    id UUID REFERENCES auth.users ON DELETE CASCADE PRIMARY KEY,
    username TEXT UNIQUE,
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

-- Card Sets table
CREATE TABLE IF NOT EXISTS public.card_sets (
    id UUID DEFAULT gen_random_uuid() PRIMARY KEY,
    user_id UUID REFERENCES auth.users(id) ON DELETE CASCADE,
    title TEXT,
    description TEXT,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    last_studied_at TIMESTAMP WITH TIME ZONE DEFAULT NULL,
    edit_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT card_sets_user_id_title_key UNIQUE (user_id, title)
);

-- Cards table
CREATE TABLE IF NOT EXISTS public.cards (
    id UUID DEFAULT gen_random_uuid() PRIMARY KEY,
    user_id UUID REFERENCES auth.users(id) ON DELETE CASCADE NOT NULL,
    cardset_id UUID REFERENCES public.card_sets(id) ON DELETE CASCADE NOT NULL,
    word TEXT,
    definition TEXT,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    starred BOOLEAN DEFAULT FALSE,
    position INT4 NOT NULL DEFAULT 0
);

-- Enable Row Level Security (RLS)
ALTER TABLE public.profiles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.card_sets ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cards ENABLE ROW LEVEL SECURITY;

-- Policies
CREATE POLICY "Profiles are viewable by owner only." ON public.profiles FOR SELECT TO authenticated USING (auth.uid() = id);
CREATE POLICY "Users can insert their own profile." ON public.profiles FOR INSERT TO authenticated WITH CHECK (auth.uid() = id);
CREATE POLICY "Users can update their own profile." ON public.profiles FOR UPDATE TO authenticated USING (auth.uid() = id);

CREATE POLICY "Users can view their own card sets." ON public.card_sets FOR SELECT TO authenticated USING (auth.uid() = user_id);
CREATE POLICY "Users can create their own card sets." ON public.card_sets FOR INSERT TO authenticated WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users can update their own card sets." ON public.card_sets FOR UPDATE TO authenticated USING (auth.uid() = user_id);
CREATE POLICY "Users can delete their own card sets." ON public.card_sets FOR DELETE TO authenticated USING (auth.uid() = user_id);

CREATE POLICY "Users can view their own cards" ON public.cards FOR SELECT TO authenticated USING ( user_id = auth.uid() );
CREATE POLICY "Users can insert their own cards" ON public.cards FOR INSERT TO authenticated WITH CHECK ( user_id = auth.uid() );
CREATE POLICY "Users can update their own cards" ON public.cards FOR UPDATE TO authenticated USING ( user_id = auth.uid() ) WITH CHECK ( user_id = auth.uid() );
CREATE POLICY "Users can delete their own cards" ON public.cards FOR DELETE TO authenticated USING ( user_id = auth.uid() );

-- grants
GRANT SELECT, INSERT, UPDATE, DELETE on public.profiles to authenticated;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.card_sets TO authenticated;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.cardS TO authenticated;

-- 현재 로그인한 사용자를 auth.users에서 삭제하는 함수
CREATE OR REPLACE FUNCTION delete_user()
RETURNS void
LANGUAGE SQL
SECURITY DEFINER -- 이 함수는 데이터베이스 관리자 권한으로 실행됨
AS $$
  DELETE FROM auth.users WHERE id = auth.uid();
$$;

-- Card set editing (keep in sync with migrations/20261128_atomic_card_set_save.sql)
CREATE OR REPLACE FUNCTION public.bump_card_set_metadata_version()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = ''
AS $$
BEGIN
    NEW.edit_version := OLD.edit_version + 1;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS card_set_metadata_version ON public.card_sets;
CREATE TRIGGER card_set_metadata_version
BEFORE UPDATE OF title, description ON public.card_sets
FOR EACH ROW
WHEN ((OLD.title, OLD.description) IS DISTINCT FROM (NEW.title, NEW.description))
EXECUTE FUNCTION public.bump_card_set_metadata_version();

CREATE OR REPLACE FUNCTION public.bump_card_set_versions_for_cards()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = ''
AS $$
DECLARE
    affected_sets uuid[];
BEGIN
    IF TG_OP = 'INSERT' THEN
        affected_sets := ARRAY(SELECT DISTINCT cardset_id FROM new_cards);
    ELSIF TG_OP = 'DELETE' THEN
        affected_sets := ARRAY(SELECT DISTINCT cardset_id FROM old_cards);
    ELSE
        affected_sets := ARRAY(
            SELECT sets.cardset_id
            FROM old_cards AS old_card
            FULL JOIN new_cards AS new_card USING (id)
            CROSS JOIN LATERAL (VALUES (old_card.cardset_id), (new_card.cardset_id)) AS sets(cardset_id)
            WHERE (old_card.cardset_id, old_card.user_id, old_card.word, old_card.definition, old_card.position)
                IS DISTINCT FROM
                  (new_card.cardset_id, new_card.user_id, new_card.word, new_card.definition, new_card.position)
        );
    END IF;

    -- Direct card writes already hold card locks. Fail promptly if an editor holds
    -- a set lock, so the two transactions never wait on each other.
    PERFORM id FROM public.card_sets
    WHERE id = ANY(affected_sets)
    ORDER BY id FOR NO KEY UPDATE NOWAIT;

    UPDATE public.card_sets SET edit_version = edit_version + 1
    WHERE id = ANY(affected_sets);
    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS cards_insert_version ON public.cards;
CREATE TRIGGER cards_insert_version AFTER INSERT ON public.cards
REFERENCING NEW TABLE AS new_cards
FOR EACH STATEMENT EXECUTE FUNCTION public.bump_card_set_versions_for_cards();

DROP TRIGGER IF EXISTS cards_update_version ON public.cards;
CREATE TRIGGER cards_update_version AFTER UPDATE ON public.cards
REFERENCING OLD TABLE AS old_cards NEW TABLE AS new_cards
FOR EACH STATEMENT EXECUTE FUNCTION public.bump_card_set_versions_for_cards();

DROP TRIGGER IF EXISTS cards_delete_version ON public.cards;
CREATE TRIGGER cards_delete_version AFTER DELETE ON public.cards
REFERENCING OLD TABLE AS old_cards
FOR EACH STATEMENT EXECUTE FUNCTION public.bump_card_set_versions_for_cards();

CREATE OR REPLACE FUNCTION public.get_card_set_for_edit(p_set_id uuid)
RETURNS jsonb
LANGUAGE sql STABLE SECURITY INVOKER
SET search_path = ''
AS $$
    SELECT jsonb_build_object(
        'set', to_jsonb(s),
        'cards', COALESCE((
            SELECT jsonb_agg(to_jsonb(c) ORDER BY c.position, c.id)
            FROM public.cards AS c
            WHERE c.cardset_id = s.id AND c.user_id = s.user_id
        ), '[]'::jsonb)
    )
    FROM public.card_sets AS s
    WHERE s.id = p_set_id AND s.user_id = auth.uid();
$$;

CREATE OR REPLACE FUNCTION public.save_card_set(
    p_set_id uuid, p_expected_version bigint, p_title text, p_description text,
    p_cards jsonb, p_deleted_ids uuid[]
)
RETURNS jsonb
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = ''
AS $$
DECLARE
    owner_id uuid := auth.uid();
    saved_set public.card_sets%ROWTYPE;
    existing_count bigint;
    distinct_count bigint;
    matched_count bigint;
    expected_updates bigint;
    applied_count bigint;
BEGIN
    IF owner_id IS NULL THEN
        RAISE EXCEPTION 'Sign in to save a study set.' USING ERRCODE = '42501';
    END IF;
    IF NULLIF(btrim(p_title), '') IS NULL OR jsonb_typeof(p_cards) IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'A study set needs a title and a list of cards.' USING ERRCODE = '22023';
    END IF;
    IF jsonb_array_length(p_cards) = 0 THEN
        RAISE EXCEPTION 'A study set needs at least one card.' USING ERRCODE = '22023';
    END IF;

    IF p_set_id IS NULL THEN
        INSERT INTO public.card_sets (user_id, title, description)
        VALUES (owner_id, p_title, p_description)
        RETURNING * INTO saved_set;
    ELSE
        SELECT * INTO saved_set FROM public.card_sets
        WHERE id = p_set_id AND user_id = owner_id
        FOR NO KEY UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'This study set is no longer available.' USING ERRCODE = 'PT404';
        END IF;
        IF saved_set.edit_version IS DISTINCT FROM p_expected_version THEN
            RAISE EXCEPTION 'This study set has changed since it was opened.' USING ERRCODE = 'PT409';
        END IF;

        IF (saved_set.title, saved_set.description) IS DISTINCT FROM (p_title, p_description) THEN
            UPDATE public.card_sets SET title = p_title, description = p_description
            WHERE id = saved_set.id AND user_id = owner_id;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'The study set could not be updated.' USING ERRCODE = '42501';
            END IF;
        END IF;
    END IF;

    SELECT count(card->>'id'), count(DISTINCT (card->>'id')::uuid), count(c.id)
    INTO existing_count, distinct_count, matched_count
    FROM jsonb_array_elements(p_cards) AS input(card)
    LEFT JOIN public.cards AS c ON c.id = (card->>'id')::uuid
        AND c.cardset_id = saved_set.id AND c.user_id = owner_id;

    IF existing_count <> distinct_count OR existing_count <> matched_count OR EXISTS (
        SELECT 1 FROM jsonb_array_elements(p_cards) AS input(card)
        WHERE jsonb_typeof(card) <> 'object' OR (card->>'id')::uuid = ANY(p_deleted_ids)
    ) THEN
        RAISE EXCEPTION 'The card selection is invalid for this study set.' USING ERRCODE = '22023';
    END IF;

    DELETE FROM public.cards
    WHERE id = ANY(p_deleted_ids) AND cardset_id = saved_set.id AND user_id = owner_id;
    GET DIAGNOSTICS applied_count = ROW_COUNT;
    IF applied_count <> COALESCE(cardinality(p_deleted_ids), 0) THEN
        RAISE EXCEPTION 'One or more cards could not be deleted.' USING ERRCODE = '42501';
    END IF;

    WITH changes AS MATERIALIZED (
        SELECT c.id, card->>'word' AS word, card->>'definition' AS definition, (ordinal - 1)::int AS position
        FROM jsonb_array_elements(p_cards) WITH ORDINALITY AS input(card, ordinal)
        JOIN public.cards AS c ON c.id = (card->>'id')::uuid
        WHERE c.cardset_id = saved_set.id AND c.user_id = owner_id
            AND (c.word, c.definition, c.position) IS DISTINCT FROM
                (card->>'word', card->>'definition', (ordinal - 1)::int)
    ), applied AS (
        UPDATE public.cards AS c
        SET word = changes.word, definition = changes.definition, position = changes.position
        FROM changes WHERE c.id = changes.id AND c.cardset_id = saved_set.id AND c.user_id = owner_id
        RETURNING c.id
    )
    SELECT (SELECT count(*) FROM changes), (SELECT count(*) FROM applied)
    INTO expected_updates, applied_count;
    IF applied_count <> expected_updates THEN
        RAISE EXCEPTION 'One or more cards could not be updated.' USING ERRCODE = '42501';
    END IF;

    INSERT INTO public.cards (id, user_id, cardset_id, word, definition, position)
    SELECT COALESCE((card->>'new_id')::uuid, gen_random_uuid()),
           owner_id, saved_set.id, card->>'word', card->>'definition', (ordinal - 1)::int
    FROM jsonb_array_elements(p_cards) WITH ORDINALITY AS input(card, ordinal)
    WHERE card->>'id' IS NULL;

    RETURN (SELECT to_jsonb(s) FROM public.card_sets AS s WHERE s.id = saved_set.id);
END;
$$;

REVOKE EXECUTE ON FUNCTION public.get_card_set_for_edit(uuid) FROM PUBLIC, anon;
REVOKE EXECUTE ON FUNCTION public.save_card_set(uuid, bigint, text, text, jsonb, uuid[]) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.get_card_set_for_edit(uuid) TO authenticated;
GRANT EXECUTE ON FUNCTION public.save_card_set(uuid, bigint, text, text, jsonb, uuid[]) TO authenticated;
