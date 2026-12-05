--liquibase formatted sql

--changeset gdamiens:alert-mute
--comment: Alerts an admin muted: not pushed to the phone until then (null: until the alert is resolved)
CREATE TABLE public.alert_mute (
    alert_id  varchar(300)  PRIMARY KEY,
    muted_at  timestamptz   NOT NULL,
    until     timestamptz
);
--rollback DROP TABLE public.alert_mute;
