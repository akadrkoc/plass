-- Per-user hold limit queries filter bookings by (user, event, status).
CREATE INDEX idx_bookings_user_event_status ON bookings (user_id, event_id, status);
