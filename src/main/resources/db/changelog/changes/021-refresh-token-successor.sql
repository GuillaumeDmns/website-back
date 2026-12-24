--liquibase formatted sql

--changeset gdamiens:refresh-token-successor
--comment: The refresh token given for a used one: used again while its successor never served, its answer was lost on the way
ALTER TABLE public.refresh_token ADD COLUMN replaced_by bigint REFERENCES public.refresh_token (id) ON DELETE SET NULL;
CREATE INDEX refresh_token_replaced_by_idx ON public.refresh_token (replaced_by);
--rollback ALTER TABLE public.refresh_token DROP COLUMN replaced_by;
