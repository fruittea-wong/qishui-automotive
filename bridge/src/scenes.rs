use crate::{is_track_id, reply, Bridge};
use serde_json::{json, Value};
use std::collections::HashSet;
use std::time::{SystemTime, UNIX_EPOCH};
use tiny_http::Request;

impl Bridge {
    pub fn scene_catalog(&self, request: Request) {
        if self.soda.cookie().trim().is_empty() {
            return reply(request, 403, json!({"error":"login_required"}));
        }
        if !self.can_search {
            return reply(request, 503, json!({"error":"signer_required"}));
        }
        let Ok(mode) = self.soda.feed_mode() else {
            return reply(request, 503, json!({"error":"scene_upstream"}));
        };
        let mut entries = vec![
            json!({"id":"familiar","name":"熟悉模式"}),
            json!({"id":"fresh","name":"新鲜模式"}),
        ];
        let mut seen = HashSet::new();
        entries.extend(
            mode.scenes()
                .into_iter()
                .filter(|scene| {
                    scene.scene_mode_id > 0
                        && !scene.text.trim().is_empty()
                        && seen.insert(scene.scene_mode_id)
                })
                .take(48)
                .map(|scene| json!({"id":scene.scene_mode_id.to_string(),"name":scene.text})),
        );
        reply(request, 200, json!({"scenes":entries}));
    }

    pub fn scene_tracks(&self, request: Request, id: &str) {
        if self.soda.cookie().trim().is_empty() {
            return reply(request, 403, json!({"error":"login_required"}));
        }
        if !self.can_search {
            return reply(request, 503, json!({"error":"signer_required"}));
        }
        let Some(preference) = scene_preference(id) else {
            return reply(request, 400, json!({"error":"invalid_scene"}));
        };
        let first_use = self.first_use;
        let body = json!({
            "feed_preference":preference, "played_media":[], "did_first_use_time":first_use,
            "is_first_request":true, "is_did_first_request":true, "feed_counts":{"mix_session_count":1}
        });
        let Ok(result) = self.soda.fetch_feed_song_tab(&body) else {
            return reply(request, 503, json!({"error":"scene_queue_upstream"}));
        };
        let Some(tracks) = parse_tracks(&result) else {
            return reply(request, 502, json!({"error":"scene_queue_invalid"}));
        };
        reply(request, 200, json!({"tracks":tracks}));
    }
}

pub fn start_time() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn scene_preference(id: &str) -> Option<Value> {
    match id {
        "fresh" | "familiar" => Some(json!({"preference_mode":id})),
        id => id
            .parse::<i64>()
            .ok()
            .filter(|id| *id > 0)
            .map(|id| json!({"scene_mode_id":id})),
    }
}

fn parse_tracks(value: &Value) -> Option<Vec<Value>> {
    let mut seen = HashSet::new();
    Some(
        value
            .get("items")?
            .as_array()?
            .iter()
            .filter_map(|item| {
                if item.get("type")?.as_str()? != "track" {
                    return None;
                }
                let track = item.pointer("/entity/track_wrapper/track")?;
                let id = track.get("id")?.as_str()?;
                if !is_track_id(id) || !seen.insert(id) {
                    return None;
                }
                let artists = track
                    .get("artists")
                    .and_then(Value::as_array)
                    .into_iter()
                    .flatten()
                    .filter_map(|artist| artist.get("name")?.as_str())
                    .take(8)
                    .collect::<Vec<_>>()
                    .join(" / ");
                Some(json!({
                    "id":id, "name":track.get("name").and_then(Value::as_str).unwrap_or("未知曲目"),
                    "artist":artists
                }))
            })
            .take(30)
            .collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn queue_skips_non_tracks_and_duplicates() {
        let item = json!({"type":"track","entity":{"track_wrapper":{"track":{
            "id":"112233445566","name":"Example","artists":[{"name":"Artist"}]
        }}}});
        let value = json!({"items":[item, {"type":"ad"}, item]});
        assert_eq!(
            parse_tracks(&value).unwrap(),
            vec![json!({
                "id":"112233445566","name":"Example","artist":"Artist"
            })]
        );
        assert_eq!(
            scene_preference("fresh"),
            Some(json!({"preference_mode":"fresh"}))
        );
        assert!(scene_preference("0").is_none());
    }
}
