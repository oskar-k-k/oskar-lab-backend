ALTER TABLE travel_saved_places ALTER COLUMN notes TYPE VARCHAR(8000);
ALTER TABLE travel_saved_places ADD COLUMN maps_url VARCHAR(2048) NOT NULL DEFAULT '';
CREATE TABLE travel_saved_references (
 place_id UUID NOT NULL REFERENCES travel_saved_places(id) ON DELETE CASCADE,
 position INTEGER NOT NULL,
 title VARCHAR(120) NOT NULL,
 url VARCHAR(2048) NOT NULL,
 PRIMARY KEY(place_id,position)
);
CREATE TABLE travel_saved_hearts (
 place_id UUID NOT NULL REFERENCES travel_saved_places(id) ON DELETE CASCADE,
 user_id UUID NOT NULL REFERENCES platform_accounts(id) ON DELETE CASCADE,
 PRIMARY KEY(place_id,user_id)
);
