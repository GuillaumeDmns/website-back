--liquibase formatted sql

--changeset gdamiens:settings
--comment: Settings changed by an admin over the configuration's (application.*), as JSON; a setting absent here has the configuration's value
CREATE TABLE public.setting (
    key         varchar(80)  PRIMARY KEY,
    value       text         NOT NULL,
    updated_at  timestamptz  NOT NULL DEFAULT now()
);
--rollback DROP TABLE public.setting;
