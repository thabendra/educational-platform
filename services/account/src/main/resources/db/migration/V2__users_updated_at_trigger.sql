-- updated_at is set only here, and an UPDATE that does not raise version is refused (PLT-03, A-29).
CREATE TRIGGER users_set_updated_at BEFORE UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
