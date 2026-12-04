--liquibase formatted sql

--changeset gdamiens:setting-history
--comment: Each change of a setting by an admin (value before and after as JSON, null for the configuration's), kept 2 years; no account
CREATE TABLE public.setting_change (
    id          bigserial    PRIMARY KEY,
    changed_at  timestamptz  NOT NULL,
    key         varchar(80)  NOT NULL,
    old_value   text,
    new_value   text
);
CREATE INDEX setting_change_changed_at ON public.setting_change (changed_at DESC);
--rollback DROP TABLE public.setting_change;
