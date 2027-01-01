use super::*;

impl Brain {
    pub(super) fn command(&self, cmd: &str, args: Value) {
        match cmd {
            "weather_refresh" => self.weather_refresh(true),
            "weather_locate" => self.weather_locate(args),
            "weather_ip_preview" => {
                // 只返回候选位置，确认前不更新天气缓存、配置或首页。
                let result = weather::ip_locate();
                self.shared.push_event(Event::CmdResult {
                    cmd: cmd.into(),
                    ok: result.is_ok(),
                    data: match result {
                        Ok((lat, lon, city)) => json!({"lat":lat,"lon":lon,"city":city}),
                        Err(e) => json!({"msg":e}),
                    },
                });
            }
            "holiday_refresh" => {
                let years: Vec<i32> = args
                    .get("years")
                    .and_then(|x| x.as_array())
                    .map(|a| a.iter().filter_map(|y| y.as_i64()).map(|y| y as i32).collect())
                    .unwrap_or_else(|| vec![2025, 2026, 2027]);
                let mut h = self.shared.holidays.lock().unwrap();
                match h.refresh(&years, 15_000) {
                    Ok(ok) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({ "years": ok, "reply": format!("已更新 {} 年节假日", ok.len()) }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "test_llm" => {
                let cfg = self.cfg();
                if !cfg.llm_is_reverse() && cfg.llm.endpoint.is_empty() {
                    self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": "未配置 LLM 地址" }),
                    });
                    return;
                }
                let lcfg = llm::LlmConfig {
                    provider: cfg.llm.provider.clone(),
                    files_dir: self.files_dir.clone(),
                    endpoint: cfg.llm.endpoint.clone(),
                    api_key: cfg.llm.api_key.clone(),
                    model: cfg.llm.model.clone(),
                    system_prompt: "你是智能音箱的语音助手，用一句话回答。".into(),
                    max_tokens: cfg.llm.max_tokens.max(512),
                    temperature: 0.6,
                    reasoning_effort: cfg.llm.reasoning_effort.clone(),
                    enable_native_search: false,
                    timeout_ms: 30_000,
                };
                let mut sink = |_d: &str| true;
                let r = llm::stream_chat(&lcfg, &[], "你好，简单介绍一下你自己", &mut sink);
                match r {
                    Ok(t) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({ "reply": t.trim() }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "music_search" => {
                let kw = args.get("keyword").and_then(|v| v.as_str()).unwrap_or("").to_string();
                if kw.is_empty() {
                    self.shared.push_event(Event::MusicResult {
                        keyword: String::new(),
                        tracks: json!([]),
                    });
                    return;
                }
                let mut mcfg = self.cfg().music;
                if let Some(req_src) = args.get("source").and_then(|v| v.as_str()) {
                    if let Some(norm) = music::normalize_source_code(req_src) {
                        mcfg.source = norm.to_string();
                    }
                }
                match music::search_with_failover(&mcfg, &kw) {
                    Ok((tracks, used_id, used_name, switched)) => {
                        self.apply_failover_switch(switched, &used_id, &used_name);
                        self.shared.push_event(Event::MusicResult {
                            keyword: kw,
                            tracks: serde_json::to_value(&tracks).unwrap_or(json!([])),
                        });
                    }
                    Err(e) => {
                        self.shared.push_event(Event::MusicResult {
                            keyword: kw,
                            tracks: json!([]),
                        });
                        self.shared.push_event(Event::error("music", e));
                    }
                }
            }
            "music_resolve" => {
                let cfg = self.cfg();
                let track: music::Track = serde_json::from_value(
                    args.get("track").cloned().unwrap_or(json!({})),
                )
                .unwrap_or_default();
                match music::resolve_with_failover(&cfg.music, &track) {
                    Ok((url, used_id, used_name, switched)) => {
                        self.apply_failover_switch(switched, &used_id, &used_name);
                        self.shared.push_event(Event::MusicUrl {
                            ok: true,
                            url,
                            name: track.name,
                            artist: track.artist,
                            msg: String::new(),
                        });
                    }
                    Err(e) => self.shared.push_event(Event::MusicUrl {
                        ok: false,
                        url: String::new(),
                        name: track.name,
                        artist: track.artist,
                        msg: e,
                    }),
                }
            }
            "music_play_query" => {
                let kw = args.get("keyword").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
                let play_mode = args
                    .get("playMode")
                    .or_else(|| args.get("play_mode"))
                    .and_then(|v| v.as_str())
                    .and_then(music::normalize_play_mode)
                    .unwrap_or("")
                    .to_string();
                let mut mcfg = self.cfg().music;
                if let Some(req_src) = args.get("source").and_then(|v| v.as_str()) {
                    if let Some(norm) = music::normalize_source_code(req_src) {
                        mcfg.source = norm.to_string();
                    }
                }
                match music::search_and_resolve_with_failover(&mcfg, &kw) {
                    Ok(res) => {
                        self.apply_failover_switch(res.switched, &res.used_source_id, &res.used_source_name);
                        let switched_source_id = if res.switched { res.used_source_id } else { String::new() };
                        self.shared.push_event(Event::MusicPlay {
                            track: res.track,
                            url: res.url,
                            tracks: res.tracks,
                            switched_source_id,
                            play_mode,
                            playlist_name: String::new(),
                        });
                    }
                    Err(e) => {
                        self.shared.push_event(Event::MusicUrl {
                            ok: false,
                            url: String::new(),
                            name: kw,
                            artist: String::new(),
                            msg: e.clone(),
                        });
                        self.shared.push_event(Event::error("music", e));
                    }
                }
            }
            "music_playlist_search" => {
                let kw = args
                    .get("keyword")
                    .or_else(|| args.get("query"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let limit = args.get("limit").and_then(|v| v.as_u64()).unwrap_or(5).clamp(1, 10) as usize;
                let mut mcfg = self.cfg().music;
                if let Some(req_src) = args.get("source").and_then(|v| v.as_str()) {
                    if let Some(norm) = music::normalize_source_code(req_src) {
                        mcfg.source = norm.to_string();
                    }
                }
                match self.exec_playlist_search(&mcfg, &kw, limit) {
                    Ok(playlists) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({
                            "keyword": kw,
                            "count": playlists.len(),
                            "playlists": playlists,
                            "reply": format!("找到 {} 个相关歌单", playlists.len()),
                        }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "music_playlist_play" => {
                let mcfg = self.cfg().music;
                let pid = args
                    .get("id")
                    .or_else(|| args.get("playlistId"))
                    .or_else(|| args.get("playlist_id"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let psrc = args.get("source").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
                let pname = args.get("name").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
                let kw = args
                    .get("keyword")
                    .or_else(|| args.get("query"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let idx = args.get("index").and_then(|v| v.as_u64()).map(|n| n as u32);
                let mode = args
                    .get("playMode")
                    .or_else(|| args.get("play_mode"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("order");
                match self.resolve_target_playlist(&mcfg, &pid, &psrc, &pname, idx, &kw) {
                    Ok(target) => match self.exec_playlist_play(&mcfg, &target, mode) {
                        Ok(res) => {
                            let switched_source_id = if res.switched {
                                res.used_source_id.clone()
                            } else {
                                String::new()
                            };
                            let pl_name = res.playlist.name.clone();
                            let pmode = res.play_mode.clone();
                            let total = res.tracks.len();
                            self.shared.push_event(Event::MusicPlay {
                                track: res.track.clone(),
                                url: res.url.clone(),
                                tracks: res.tracks.clone(),
                                switched_source_id,
                                play_mode: pmode.clone(),
                                playlist_name: pl_name.clone(),
                            });
                            self.shared.push_event(Event::CmdResult {
                                cmd: cmd.into(),
                                ok: true,
                                data: json!({
                                    "playlist": res.playlist,
                                    "playlistName": pl_name,
                                    "playMode": pmode,
                                    "track": res.track,
                                    "url": res.url,
                                    "tracks": res.tracks,
                                    "total": total,
                                    "reply": format!("正在播放歌单《{}》", pl_name),
                                }),
                            });
                        }
                        Err(e) => {
                            self.shared.push_event(Event::error("music", &e));
                            self.shared.push_event(Event::CmdResult {
                                cmd: cmd.into(),
                                ok: false,
                                data: json!({ "reply": e }),
                            });
                        }
                    },
                    Err(e) => {
                        self.shared.push_event(Event::error("music", &e));
                        self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: false,
                            data: json!({ "reply": e }),
                        });
                    }
                }
            }
            "skill_voice_playlist" => {
                let text = args.get("text").and_then(|v| v.as_str()).unwrap_or("").to_string();
                let cfg = self.cfg();
                let has_cached_pl = !self.audio.lock().unwrap().last_playlists.is_empty();
                let intent = if has_cached_pl {
                    parse_contextual_playlist_index(&text)
                        .map(|(idx, mode)| skills::Intent::PlaylistPlay {
                            query: None,
                            index: Some(idx),
                            play_mode: mode,
                        })
                        .unwrap_or_else(|| skills::parse(&text))
                } else {
                    skills::parse(&text)
                };
                let turn_id = self.shared.new_turn();
                self.audio.lock().unwrap().turn_id = turn_id;
                self.handle_playlist_voice(&cfg, &intent, turn_id);
            }
            "music_source_test" => {
                let id = args.get("id").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
                let cfg = self.cfg();
                match music::test_source(&cfg.music, &id) {
                    Ok(reply) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({ "id": id, "reply": reply }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "id": id, "reply": e }),
                    }),
                }
            }
            "book_test" => {
                let mut bcfg = self.cfg().book;
                if let Some(u) = args.get("baseUrl").and_then(|v| v.as_str()) {
                    bcfg.base_url = u.trim().to_string();
                }
                if let Some(t) = args.get("token").and_then(|v| v.as_str()) {
                    bcfg.token = t.trim().to_string();
                }
                match book::test_connection(&bcfg) {
                    Ok((count, reply)) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({ "count": count, "reply": reply }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "book_list" => {
                let cfg = self.cfg();
                let kw = args.get("keyword").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
                let limit = args.get("limit").and_then(|v| v.as_u64()).unwrap_or(20) as u32;
                match book::list_books(&cfg.book, &kw, limit) {
                    Ok(books) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({
                            "count": books.len(),
                            "books": books,
                            "reply": format!("共获取 {} 本绘本", books.len())
                        }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "book_play" => {
                let cfg = self.cfg();
                let req = BookPlayRequest {
                    query: args.get("query").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
                    album: args.get("album").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
                    chapter: args.get("chapter").and_then(|v| v.as_str()).unwrap_or("").trim().to_string(),
                    album_id: args.get("albumId").or_else(|| args.get("album_id")).and_then(|v| v.as_u64()).unwrap_or(0),
                    chapter_id: args.get("chapterId").or_else(|| args.get("chapter_id")).and_then(|v| v.as_u64()).unwrap_or(0),
                    index: args.get("index").and_then(|v| v.as_u64()).unwrap_or(0) as u32,
                    random: args.get("random").and_then(|v| v.as_bool()).unwrap_or(false),
                    resume: args.get("resume").and_then(|v| v.as_bool()).unwrap_or(false),
                };
                match book::resolve_play(&cfg.book, &req) {
                    Ok(r) => {
                        self.shared.push_event(Event::MusicPlay {
                            track: r.track.clone(),
                            url: r.url.clone(),
                            tracks: r.tracks.clone(),
                            switched_source_id: String::new(),
                            play_mode: String::new(),
                            playlist_name: String::new(),
                        });
                        self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: true,
                            data: json!({
                                "album": r.album_title,
                                "chapter": r.chapter_title,
                                "index": r.chapter_index,
                                "totalChapters": r.total_chapters,
                                "track": r.track,
                                "url": r.url,
                                "tracks": r.tracks,
                                "reply": format!("正在播放《{}》- {}", r.album_title, r.chapter_title),
                            }),
                        });
                    }
                    Err(e) => {
                        self.shared.push_event(Event::error("book", &e));
                        self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: false,
                            data: json!({ "reply": e }),
                        });
                    }
                }
            }
            "test_tts" => {
                let cfg = self.cfg();
                let text = args
                    .get("text")
                    .and_then(|v| v.as_str())
                    .unwrap_or("你好，我是糖包音箱，当前语音合成工作正常。")
                    .to_string();
                let eng = args
                    .get("engine")
                    .and_then(|v| v.as_str())
                    .unwrap_or(&cfg.tts.engine);
                if eng == "doubao" {
                    let voice = args
                        .get("doubaoVoice")
                        .and_then(|v| v.as_str())
                        .unwrap_or(&cfg.tts.doubao_voice);
                    let speed = args
                        .get("doubaoSpeed")
                        .and_then(|v| v.as_f64())
                        .map(|f| f as f32)
                        .unwrap_or(cfg.tts.doubao_speed);
                    match doubao_tts::synthesize(&self.files_dir, voice, speed, &text, None) {
                        Ok(out) => {
                            let n = out.pcm.len();
                            self.shared.tts_begin_stream(out.sample_rate);
                            self.shared.tts_push(&out.pcm, out.sample_rate);
                            self.shared.tts_finish_stream();
                            self.shared.push_event(Event::SpeakStart {
                                engine: "cloud".into(),
                                sample_rate: out.sample_rate,
                                text: String::new(),
                                rate: 0.0,
                                turn_id: 0,
                            });
                            self.shared.push_event(Event::SpeakStreamEnd);
                            {
                                let mut a = self.audio.lock().unwrap();
                                a.set_state_state_only(State::Speaking);
                                a.on_playback_start();
                            }
                            self.shared.push_event(Event::CmdResult {
                                cmd: cmd.into(),
                                ok: true,
                                data: json!({ "reply": format!("豆包语音合成成功（{} 采样点 / {} Hz）", n, out.sample_rate) }),
                            });
                        }
                        Err(e) => self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: false,
                            data: json!({ "reply": e }),
                        }),
                    }
                } else if eng == "cloud" && !cfg.tts.endpoint.is_empty() {
                    match tts::synthesize(
                        &tts::TtsConfig {
                            endpoint: cfg.tts.endpoint.clone(),
                            api_key: cfg.tts.api_key.clone(),
                            model: cfg.tts.model.clone(),
                            voice: cfg.tts.voice.clone(),
                            speed: cfg.tts.speed,
                            timeout_ms: 60_000,
                        },
                        &text,
                    ) {
                        Ok(out) => {
                            let n = out.pcm.len();
                            self.shared.tts_begin_stream(out.sample_rate);
                            self.shared.tts_push(&out.pcm, out.sample_rate);
                            self.shared.tts_finish_stream();
                            self.shared.push_event(Event::SpeakStart {
                                engine: "cloud".into(),
                                sample_rate: out.sample_rate,
                                text: String::new(),
                                rate: 0.0,
                                turn_id: 0,
                            });
                            self.shared.push_event(Event::SpeakStreamEnd);
                            {
                                let mut a = self.audio.lock().unwrap();
                                a.set_state_state_only(State::Speaking);
                                a.on_playback_start();
                            }
                            self.shared.push_event(Event::CmdResult {
                                cmd: cmd.into(),
                                ok: true,
                                data: json!({ "reply": format!("已合成 {} 个采样点", n) }),
                            });
                        }
                        Err(e) => self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: false,
                            data: json!({ "reply": e }),
                        }),
                    }
                } else {
                    self.shared.push_event(Event::SpeakStart {
                        engine: "system".into(),
                        sample_rate: 0,
                        text: text.clone(),
                        rate: cfg.tts.rate,
                        turn_id: 0,
                    });
                    self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({ "reply": "已交给系统语音播报" }),
                    });
                }
            }
            "remote_voice_pcm" => {
                // 手机「遥控器」App 录好的 16kHz 单声道 PCM16（base64 小端字节），
                // 直接走与唤醒词完全相同的 utterance 链路：ASR → 本地技能 / LLM → 音箱端 TTS 播报。
                let b64 = args.get("pcmB64").and_then(|x| x.as_str()).unwrap_or("");
                let bytes = match base64::engine::general_purpose::STANDARD.decode(b64) {
                    Ok(b) if b.len() >= 3200 && b.len() % 2 == 0 && b.len() <= 4 * 1024 * 1024 => b,
                    _ => {
                        self.shared.push_event(Event::error("asr", "遥控语音 PCM 长度异常或 base64 无效"));
                        return;
                    }
                };
                let pcm: Vec<f32> = bytes
                    .chunks_exact(2)
                    .map(|c| (i16::from_le_bytes([c[0], c[1]]) as f32) / 32768.0)
                    .collect();
                self.shared.push_event(Event::Log {
                    level: "info".into(),
                    msg: format!("收到手机遥控语音（{} 样本），开始识别", pcm.len()),
                });
                let turn_id = self.shared.new_turn();
                self.audio.lock().unwrap().turn_id = turn_id;
                self.utterance(pcm, false, turn_id);
            }
            "test_asr" => {
                let cfg = self.cfg();
                let prov = args
                    .get("provider")
                    .and_then(|v| v.as_str())
                    .unwrap_or(&cfg.asr.provider);
                if prov.eq_ignore_ascii_case("doubao") {
                    // 发送 0.5 秒静音到豆包 ASR 验证凭据注册/WS 连通性（未识别到语音亦代表链路连通）
                    let silence = vec![0i16; 8_000];
                    match doubao::transcribe(&self.files_dir, &silence) {
                        Ok(t) => self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: true,
                            data: json!({ "reply": format!("豆包 ASR 连通正常（{}）", t) }),
                        }),
                        Err(e) if e.contains("没有识别到语音") => {
                            self.shared.push_event(Event::CmdResult {
                                cmd: cmd.into(),
                                ok: true,
                                data: json!({ "reply": "豆包 ASR 服务连通正常（凭据有效）" }),
                            });
                        }
                        Err(e) => self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: false,
                            data: json!({ "reply": e }),
                        }),
                    }
                } else {
                    let ep = args
                        .get("endpoint")
                        .and_then(|v| v.as_str())
                        .unwrap_or(&cfg.asr.endpoint);
                    let key = args
                        .get("apiKey")
                        .and_then(|v| v.as_str())
                        .unwrap_or(&cfg.asr.api_key);
                    let model = args
                        .get("model")
                        .and_then(|v| v.as_str())
                        .unwrap_or(&cfg.asr.model);
                    let lang = args
                        .get("language")
                        .and_then(|v| v.as_str())
                        .unwrap_or(&cfg.asr.language);
                    if ep.trim().is_empty() {
                        self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: false,
                            data: json!({ "reply": "未配置自定义 ASR 地址" }),
                        });
                        return;
                    }
                    let silence = vec![0i16; 8_000];
                    let acfg = asr::AsrConfig {
                        endpoint: ep.to_string(),
                        api_key: key.to_string(),
                        model: model.to_string(),
                        language: lang.to_string(),
                        timeout_ms: 20_000,
                    };
                    match asr::transcribe(&acfg, &silence, 16_000) {
                        Ok(t) => self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: true,
                            data: json!({ "reply": format!("自定义 ASR 连通正常（{}）", t) }),
                        }),
                        Err(e) if e.contains("没有识别到语音") || e.contains("空") => {
                            self.shared.push_event(Event::CmdResult {
                                cmd: cmd.into(),
                                ok: true,
                                data: json!({ "reply": "自定义 ASR 接口连通正常" }),
                            });
                        }
                        Err(e) => self.shared.push_event(Event::CmdResult {
                            cmd: cmd.into(),
                            ok: false,
                            data: json!({ "reply": e }),
                        }),
                    }
                }
            }
            "list_llm_models" => {
                let cfg = self.cfg();
                let prov = cfg.llm.provider.trim().to_ascii_lowercase();
                if prov == "deepseek_web" || prov == "doubao_web" {
                    let models: Vec<&str> = if prov == "deepseek_web" {
                        vec!["deepseek-web"]
                    } else {
                        vec![
                            "doubao-fast",
                            "doubao-turbo",
                            "doubao-pro",
                            "doubao-lite",
                            "doubao-auto",
                            "doubao-think",
                        ]
                    };
                    self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({
                            "models": models,
                            "count": models.len(),
                            "reply": format!("已拉取 {} 个模型", models.len())
                        }),
                    });
                    return;
                }
                let ep = args
                    .get("endpoint")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or(&cfg.llm.endpoint);
                let key = args
                    .get("apiKey")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or(&cfg.llm.api_key);
                match llm::list_models(ep, key, 20_000) {
                    Ok(models) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({
                            "models": models,
                            "count": models.len(),
                            "reply": format!("已拉取 {} 个模型", models.len())
                        }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "doubao_tts_qr_start" => match doubao_tts::qr_start(&self.files_dir) {
                Ok(r) => self.shared.push_event(Event::CmdResult {
                    cmd: cmd.into(),
                    ok: true,
                    data: serde_json::to_value(r).unwrap_or(json!({})),
                }),
                Err(e) => self.shared.push_event(Event::CmdResult {
                    cmd: cmd.into(),
                    ok: false,
                    data: json!({ "reply": e }),
                }),
            },
            "doubao_tts_qr_poll" => {
                let token = args
                    .get("token")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                match doubao_tts::qr_poll(&self.files_dir, token) {
                    Ok(r) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: serde_json::to_value(r).unwrap_or(json!({})),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "deepseek_web_login" => {
                let mobile = args.get("mobile").and_then(|v| v.as_str()).unwrap_or("");
                let area_code = args.get("areaCode").and_then(|v| v.as_str()).unwrap_or("+86");
                let email = args.get("email").and_then(|v| v.as_str()).unwrap_or("");
                let password = args.get("password").and_then(|v| v.as_str()).unwrap_or("");
                match deepseek_web::login_password(mobile, area_code, email, password) {
                    Ok(token) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({ "token": token }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "deepseek_web_send_sms_code" => {
                let mobile = args.get("mobile").and_then(|v| v.as_str()).unwrap_or("");
                match deepseek_web::send_sms_verification_code(mobile) {
                    Ok(secs) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({
                            "sendWindowSecs": secs,
                            "message": format!("验证码已发送，{} 秒后可重发", secs)
                        }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            "deepseek_web_login_sms" => {
                let mobile = args.get("mobile").and_then(|v| v.as_str()).unwrap_or("");
                let area_code = args.get("areaCode").and_then(|v| v.as_str()).unwrap_or("+86");
                let sms_code = args
                    .get("smsCode")
                    .or_else(|| args.get("code"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                match deepseek_web::login_with_mobile_sms(mobile, area_code, sms_code) {
                    Ok(token) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: true,
                        data: json!({ "token": token }),
                    }),
                    Err(e) => self.shared.push_event(Event::CmdResult {
                        cmd: cmd.into(),
                        ok: false,
                        data: json!({ "reply": e }),
                    }),
                }
            }
            _ => {}
        }
    }
}

impl Engine {
    /// 同步命令（必须快速返回；网络类命令走工作线程）。
    pub fn request(&mut self, raw: &str) -> String {
        let v: Value = serde_json::from_str(raw).unwrap_or_else(|_| json!({}));
        let cmd = v.get("cmd").and_then(|x| x.as_str()).unwrap_or("").to_string();
        match cmd.as_str() {
            "templates" => {
                let a = self.audio.lock().unwrap();
                let words = a.word_list();
                json!({ "ok": true, "words": words, "ready": !a.templates.is_empty() }).to_string()
            }
            "enroll_start" => {
                let name = v.get("name").and_then(|x| x.as_str()).unwrap_or("糖包糖包").to_string();
                let shared = self.shared.clone();
                self.audio.lock().unwrap().enroll_start(&shared, &name);
                json!({ "ok": true }).to_string()
            }
            "enroll_stop" => {
                let shared = self.shared.clone();
                let ok = self.audio.lock().unwrap().enroll_stop(&shared);
                json!({ "ok": true, "saved": ok }).to_string()
            }
            "enroll_cancel" => {
                let mut a = self.audio.lock().unwrap();
                a.enrolling = false;
                a.enroll_buf.clear();
                a.enroll_speech = false;
                a.enroll_silent_ms = 0;
                json!({ "ok": true }).to_string()
            }
            "delete_template" => {
                let name = v.get("name").and_then(|x| x.as_str()).unwrap_or("").to_string();
                let removed = self.audio.lock().unwrap().delete_template(&name);
                json!({ "ok": removed }).to_string()
            }
            "alarm_next" => {
                let a = v.get("alarm").cloned().unwrap_or(json!({}));
                let now = v
                    .get("nowMs")
                    .and_then(|x| x.as_i64())
                    .unwrap_or_else(|| civil::to_ms(civil::Date::new(2026, 1, 1), 0, 0, 480));
                let tz = v.get("tzMin").and_then(|x| x.as_i64()).unwrap_or(480) as i32;
                match serde_json::from_value::<Alarm>(a) {
                    Ok(mut al) => {
                        al.normalize();
                        let h = self.shared.holidays.lock().unwrap();
                        let ctx = AlarmCtx { holidays: &h, tz_min: tz };
                        let desc = al.describe();
                        match al.next_trigger(now, &ctx) {
                            Some(f) => json!({
                                "ok": true,
                                "nextAtMs": f.at_ms,
                                "date": f.date.iso(),
                                "time": format!("{:02}:{:02}", f.hour, f.minute),
                                "weekday": f.date.weekday_cn(),
                                "rule": f.rule,
                                "desc": desc,
                            })
                            .to_string(),
                            None => json!({ "ok": true, "nextAtMs": 0, "desc": desc }).to_string(),
                        }
                    }
                    Err(e) => json!({ "ok": false, "msg": e.to_string() }).to_string(),
                }
            }
            "alarm_rules" => json!({
                "ok": true,
                "kinds": ["once", "daily", "weekdays", "legalWorkday", "legalRestDay",
                          "interval", "monthlyDay", "specificDates", "shift", "bigSmallWeek"],
            })
            .to_string(),
            "holiday_status" => self.shared.holidays.lock().unwrap().status_json(),
            "wake_hit" => {
                // 端侧唤醒词引擎命中（Java 的 sherpa-onnx KWS）
                let word = v
                    .get("word")
                    .and_then(|x| x.as_str())
                    .unwrap_or("糖包糖包")
                    .to_string();
                let score = v.get("score").and_then(|x| x.as_f64()).unwrap_or(0.0) as f32;
                let shared = self.shared.clone();
                self.audio.lock().unwrap().external_wake(&shared, &word, score);
                json!({ "ok": true, "word": word }).to_string()
            }
            "wake_ack_done" => {
                // 「我在」应答音已实际播完（Java 按 AudioTrack 播放头确认），正式进入聆听
                let shared = self.shared.clone();
                let mut a = self.audio.lock().unwrap();
                if a.state == State::Waked {
                    let now = now_ms();
                    a.waked_deadline = 0;
                    a.begin_listen(&shared, now);
                }
                json!({ "ok": true, "state": a.state.as_str() }).to_string()
            }
            "kws_ready" => {
                let ready = v.get("ready").and_then(|x| x.as_bool()).unwrap_or(false);
                let reason = v.get("reason").and_then(|x| x.as_str()).unwrap_or("");
                self.audio.lock().unwrap().kws_external = ready;
                if !ready && !reason.is_empty() {
                    self.shared.push_event(Event::Log {
                        level: "info".into(),
                        msg: format!("端侧唤醒不可用（{}），继续用录制模板或点按唤醒", reason),
                    });
                }
                json!({ "ok": true, "ready": ready }).to_string()
            }
            "audio_path" => {
                // Java 采集链路打开/切换后上报：aec=true 表示实际走 VOICE_COMMUNICATION 的
                // HAL AEC 或 AcousticEchoCanceler 已成功 enable，不依赖 isAvailable() 猜测。
                let aec = v.get("aec").and_then(|x| x.as_bool()).unwrap_or(false);
                let source = v.get("source").and_then(|x| x.as_str()).unwrap_or("");
                let (changed, src_changed) = {
                    let mut a = self.audio.lock().unwrap();
                    let old = a.aec_path;
                    a.aec_path = aec;
                    let sc = !source.is_empty() && !a.last_audio_source.is_empty() && a.last_audio_source != source;
                    if !source.is_empty() {
                        a.last_audio_source = source.to_string();
                    }
                    // 聆听中且尚未确认开口时发生采集源切换（如 VOICE_RECOGNITION -> VOICE_COMMUNICATION）：
                    // 吸收前 10 帧（200ms）过渡爆音并重标定新源的真实底噪。
                    if sc && matches!(a.state, State::Waked | State::Listening | State::Followup) && !a.had_speech {
                        a.listen_reanchor_frames = 10;
                        a.listen_floor_win.clear();
                        a.listen_reanchor_sum_db = 0.0;
                        a.listen_reanchor_count = 0;
                        a.listen_rms.clear();
                        a.voice_run_ms = 0;
                        a.voice_idle_ms = 0;
                    }
                    (old != aec, sc)
                };
                if changed || src_changed {
                    let msg = format!(
                        "采集链路更新：source={} aec={}",
                        if source.is_empty() { "unknown" } else { source },
                        if aec { "可用" } else { "未启用" }
                    );
                    self.shared.push_event(Event::Log { level: "info".into(), msg });
                }
                json!({ "ok": true, "aec": aec }).to_string()
            }
            "asr_ready" => {
                let ready = v.get("ready").and_then(|x| x.as_bool()).unwrap_or(false);
                self.audio.lock().unwrap().asr_local_ready = ready;
                json!({ "ok": true, "ready": ready }).to_string()
            }
            "asr_result" | "asr_failed" => {
                let id = v.get("id").and_then(Value::as_u64).filter(|id| *id != 0);
                let mut a = self.audio.lock().unwrap();
                if a.state != State::Thinking || id.is_none()
                    || a.pending_utterance.as_ref().map(|(pid, _)| *pid) != id
                {
                    return json!({ "ok": false, "msg": "没有待识别的录音" }).to_string();
                }
                let pending_turn = a.pending_turn;
                a.pending_utterance = None;
                a.pending_turn = 0;
                if pending_turn == 0 || !self.shared.is_turn(pending_turn) {
                    // 新请求/打断/停止后到达的旧识别回调：丢弃，不得改动新轮次状态。
                    return json!({ "ok": false, "msg": "录音轮次已失效" }).to_string();
                }
                let text = v.get("text").and_then(Value::as_str).unwrap_or("").trim();
                let failed = cmd == "asr_failed";
                if failed || text.is_empty() {
                    let reason = if failed {
                        v.get("reason").and_then(Value::as_str).unwrap_or("端侧识别失败")
                    } else {
                        "没听清，请再说一次"
                    };
                    self.shared.invalidate_turn(pending_turn);
                    self.shared.push_event(Event::error("asr", reason));
                    a.set_state(&self.shared, State::Sleep);
                    return json!({ "ok": failed }).to_string();
                }
                a.clear_barge_suspect();
                let _ = self.tx.send(Job::AsrText(text.to_owned(), pending_turn));
                json!({ "ok": true }).to_string()
            }
            "asr_status" => {
                let a = self.audio.lock().unwrap();
                json!({
                    "ok": true,
                    "ready": a.asr_local_ready,
                    "kwsReady": a.kws_external,
                    "pending": a.pending_utterance.is_some(),
                    "mode": "local",
                })
                .to_string()
            }
            "holiday_refresh" => {
                let years: Vec<i32> = v
                    .get("years")
                    .and_then(|x| x.as_array())
                    .map(|a| a.iter().filter_map(|y| y.as_i64()).map(|y| y as i32).collect())
                    .unwrap_or_else(|| vec![2025, 2026, 2027]);
                let _ = self.tx.send(Job::Cmd("holiday_refresh".into(), json!({ "years": years })));
                json!({ "ok": true, "queued": true }).to_string()
            }
            "playback_started" => {
                let shared = self.shared.clone();
                let mut a = self.audio.lock().unwrap();
                a.exit_conversation(&shared);
                json!({ "ok": true, "state": a.state.as_str() }).to_string()
            }
            "stop_speak" => {
                let shared = self.shared.clone();
                let turn_id = {
                    let mut a = self.audio.lock().unwrap();
                    let tid = a.turn_id;
                    shared.interrupt.store(true, Ordering::SeqCst);
                    shared.invalidate_turn(tid);
                    shared.tts_clear();
                    a.gate.end();
                    shared.push_event(Event::SpeakEnd {
                        interrupted: true,
                        turn_id: tid,
                    });
                    a.rec.clear();
                    a.had_speech = false;
                    a.set_state(&shared, State::Sleep);
                    tid
                };
                let _ = turn_id;
                json!({ "ok": true }).to_string()
            }
            "start_listen" => {
                let shared = self.shared.clone();
                let mut a = self.audio.lock().unwrap();
                let now = now_ms();
                a.begin_listen(&shared, now);
                json!({ "ok": true }).to_string()
            }
            "skill_parse" => {
                let text = v.get("text").and_then(|x| x.as_str()).unwrap_or("");
                let intent = skills::parse(text);
                json!({
                    "ok": true,
                    "intent": serde_json::to_value(&intent).unwrap_or(json!({})),
                    "local": intent.is_local(),
                })
                .to_string()
            }
            "simulate_text" => {
                // 调试/文字指令入口：跳过 ASR，直接把文本喂给技能解析
                let text = v.get("text").and_then(|x| x.as_str()).unwrap_or("").to_string();
                if text.is_empty() {
                    return json!({ "ok": false, "msg": "text 为空" }).to_string();
                }
                let has_cached_pl = !self.audio.lock().unwrap().last_playlists.is_empty();
                let intent = if has_cached_pl {
                    parse_contextual_playlist_index(&text)
                        .map(|(idx, mode)| skills::Intent::PlaylistPlay {
                            query: None,
                            index: Some(idx),
                            play_mode: mode,
                        })
                        .unwrap_or_else(|| skills::parse(&text))
                } else {
                    skills::parse(&text)
                };
                let mut handled_local = false;
                let weather_query = matches!(intent, skills::Intent::AskWeather);
                match &intent {
                    // 天气由核心合成，需要同对话一样分配轮次并中止上一轮播放。
                    skills::Intent::AskWeather => {}
                    skills::Intent::PlaylistSearch { .. } | skills::Intent::PlaylistPlay { .. } => {
                        handled_local = true;
                        let _ = self.tx.send(Job::Cmd(
                            "skill_voice_playlist".into(),
                            json!({ "text": text }),
                        ));
                    }
                    skills::Intent::BookPlay { query, random } => {
                        if self.audio.lock().unwrap().cfg.book.ready() {
                            handled_local = true;
                            let _ = self.tx.send(Job::Cmd(
                                "book_play".into(),
                                json!({
                                    "query": query.clone().unwrap_or_default(),
                                    "random": *random || query.is_none(),
                                }),
                            ));
                        }
                    }
                    _ if intent.is_local() => {
                        handled_local = true;
                        self.shared.push_event(Event::Skill {
                            intent: serde_json::to_value(&intent).unwrap_or(json!({})),
                        });
                        if matches!(intent, skills::Intent::Stop) {
                            self.shared.invalidate_active_turn();
                            let shared = self.shared.clone();
                            let mut a = self.audio.lock().unwrap();
                            a.rec.clear();
                            a.had_speech = false;
                            a.set_state(&shared, State::Sleep);
                        }
                    }
                    _ => {}
                }
                if !handled_local {
                    if !weather_query {
                        self.shared.push_event(Event::Log {
                            level: "info".into(),
                            msg: format!("非本地技能，交给对话引擎（{} 字）", text.chars().count()),
                        });
                    }
                    let (old_turn, was_speaking) = {
                        let a = self.audio.lock().unwrap();
                        (a.turn_id, a.state == State::Speaking)
                    };
                    let turn_id = self.shared.new_turn();
                    if was_speaking {
                        // 新文字请求打断旧播报：先通知 Java 立即停播，避免与新闻答串音。
                        self.shared.push_event(Event::SpeakEnd {
                            interrupted: true,
                            turn_id: old_turn,
                        });
                    }
                    {
                        let shared = self.shared.clone();
                        let mut a = self.audio.lock().unwrap();
                        a.pending_utterance = None;
                        a.pending_turn = 0;
                        a.turn_id = turn_id;
                        a.set_state(&shared, State::Thinking);
                    }
                    let job = if weather_query {
                        handled_local = true;
                        Job::Weather { text, turn_id, refresh: false }
                    } else {
                        Job::AsrText(text, turn_id)
                    };
                    let _ = self.tx.send(job);
                }
                json!({ "ok": true, "local": handled_local }).to_string()
            }
            "vision_status" => tools::vision_status_json(&self.audio.lock().unwrap().cfg).to_string(),
            "diag" => {
                let a = self.audio.lock().unwrap();
                let mut diag = json!({
                    "ok": true,
                    "version": crate::VERSION,
                    "vad_db": (a.level_db * 10.0).round() / 10.0,
                    "ambient_db": (a.listen_ambient_db * 10.0).round() / 10.0,
                    "noise_db": (a.vad.noise_db() * 10.0).round() / 10.0,
                    "echo_baseline_db": (a.gate.baseline_db() * 10.0).round() / 10.0,
                    "false_barge_count": a.false_barge_count,
                    "force_keyword_barge": a.force_keyword_barge,
                    "aec_path": a.aec_path,
                    "templates": a.templates.len(),
                    "kwsExternal": a.kws_external,
                    "state": a.state.as_str(),
                    "running": self.running,
                });
                if let (Some(dst), Some(src)) = (
                    diag.as_object_mut(),
                    self.shared.stage_metrics().as_object().cloned(),
                ) {
                    for (k, v) in src {
                        dst.insert(k, v);
                    }
                }
                diag.to_string()
            }
            "set_config" => {
                if let Some(c) = v.get("json") {
                    let mut cfg = self.cfg.clone();
                    cfg.apply_json(&c.to_string());
                    self.set_config(cfg);
                }
                json!({ "ok": true }).to_string()
            }
            "music_import" => {
                let raw = v.get("content").and_then(|x| x.as_str()).unwrap_or("");
                if raw.len() > music::MUSIC_IMPORT_MAX_BYTES {
                    return json!({ "ok": false, "msg": "导入文件超过 4MB 上限，未做任何修改" }).to_string();
                }
                let mut cfg = self.audio.lock().unwrap().cfg.clone();
                let res = if music::is_lx_js_script(raw) {
                    music::import_lx_script(raw, &self.files_dir.join("music_scripts"), &cfg.music)
                        .map(|s| vec![s])
                } else {
                    music::parse_import_sources(raw, &cfg.music)
                };
                match res {
                    Ok(sources) => {
                        let count = cfg.music.upsert_sources(sources);
                        let m = cfg.music.clone();
                        self.set_config(cfg);
                        json!({
                            "ok": true,
                            "count": count,
                            "music": m,
                        })
                        .to_string()
                    }
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "music_source_select" => {
                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").trim();
                let mut cfg = self.audio.lock().unwrap().cfg.clone();
                match cfg.music.select_source(id) {
                    Ok(()) => {
                        let m = cfg.music.clone();
                        self.set_config(cfg);
                        json!({ "ok": true, "music": m }).to_string()
                    }
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "music_source_delete" => {
                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").trim();
                let mut cfg = self.audio.lock().unwrap().cfg.clone();
                let removed_file = cfg
                    .music
                    .sources
                    .iter()
                    .find(|s| s.id == id)
                    .map(|s| s.script_file.clone())
                    .unwrap_or_default();
                match cfg.music.delete_source(id) {
                    Ok(()) => {
                        music::remove_script_if_unused(
                            &self.files_dir.join("music_scripts"),
                            &removed_file,
                            &cfg.music.sources,
                        );
                        let m = cfg.music.clone();
                        self.set_config(cfg);
                        json!({ "ok": true, "music": m }).to_string()
                    }
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "music_source_toggle" => {
                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").trim();
                let enabled = v.get("enabled").and_then(|x| x.as_bool());
                let mut cfg = self.audio.lock().unwrap().cfg.clone();
                match cfg.music.toggle_source(id, enabled) {
                    Ok(now_on) => {
                        let m = cfg.music.clone();
                        self.set_config(cfg);
                        json!({ "ok": true, "enabled": now_on, "music": m }).to_string()
                    }
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "music_source_move" => {
                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").trim();
                let delta = v.get("delta").and_then(|x| x.as_i64()).map(|d| d as i32).unwrap_or_else(|| {
                    match v.get("direction").and_then(|x| x.as_str()).unwrap_or("") {
                        "up" => -1,
                        "down" => 1,
                        _ => 0,
                    }
                });
                let mut cfg = self.audio.lock().unwrap().cfg.clone();
                match cfg.music.move_source(id, delta) {
                    Ok(()) => {
                        let m = cfg.music.clone();
                        self.set_config(cfg);
                        json!({ "ok": true, "music": m }).to_string()
                    }
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "music_source_save" => {
                let src_val = v.get("source").cloned().unwrap_or_else(|| v.clone());
                let src: music::MusicSource = match serde_json::from_value(src_val) {
                    Ok(s) => s,
                    Err(e) => return json!({ "ok": false, "msg": format!("参数错误：{}", e) }).to_string(),
                };
                let mut cfg = self.audio.lock().unwrap().cfg.clone();
                match cfg.music.save_source(src) {
                    Ok(saved) => {
                        let m = cfg.music.clone();
                        self.set_config(cfg);
                        json!({ "ok": true, "source": saved, "music": m }).to_string()
                    }
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "doubao_tts_status" => {
                let st = doubao_tts::status_summary(&self.files_dir);
                json!({
                    "ok": true,
                    "loggedIn": st.logged_in,
                    "accountHint": st.account_hint,
                    "updatedAtMs": st.updated_at_ms
                })
                .to_string()
            }
            "doubao_tts_voices" => {
                let vs = doubao_tts::list_voices();
                json!({
                    "ok": true,
                    "defaultVoice": doubao_tts::DEFAULT_VOICE,
                    "voices": vs
                })
                .to_string()
            }
            "doubao_tts_set_cookie" => {
                let raw = v.get("cookie").and_then(|x| x.as_str()).unwrap_or("");
                match doubao_tts::set_cookie_raw(&self.files_dir, raw) {
                    Ok(st) => json!({
                        "ok": true,
                        "loggedIn": st.logged_in,
                        "accountHint": st.account_hint,
                        "updatedAtMs": st.updated_at_ms
                    })
                    .to_string(),
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "doubao_tts_logout" => match doubao_tts::clear_creds(&self.files_dir) {
                Ok(()) => json!({ "ok": true, "loggedIn": false }).to_string(),
                Err(e) => json!({ "ok": false, "msg": e }).to_string(),
            },
            "memory_list" => {
                let items = memory::list(&self.files_dir);
                json!({ "ok": true, "items": items }).to_string()
            }
            "memory_add" => {
                let content = v.get("content").and_then(|x| x.as_str()).unwrap_or("");
                let category = v.get("category").and_then(|x| x.as_str()).unwrap_or("other");
                match memory::save(&self.files_dir, content, category) {
                    Ok(item) => json!({ "ok": true, "item": item }).to_string(),
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "memory_delete" => {
                let key = v
                    .get("id")
                    .or_else(|| v.get("keyword"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("");
                match memory::delete(&self.files_dir, key) {
                    Ok(deleted) => json!({ "ok": true, "deleted": deleted }).to_string(),
                    Err(e) => json!({ "ok": false, "msg": e }).to_string(),
                }
            }
            "memory_clear" => match memory::clear(&self.files_dir) {
                Ok(()) => json!({ "ok": true }).to_string(),
                Err(e) => json!({ "ok": false, "msg": e }).to_string(),
            },
            "weather_refresh" | "weather_locate" | "weather_ip_preview" | "test_llm" | "test_tts" | "test_asr"
            | "list_llm_models" | "doubao_tts_qr_start" | "doubao_tts_qr_poll"
            | "deepseek_web_login" | "deepseek_web_send_sms_code" | "deepseek_web_login_sms"
            | "music_search" | "music_resolve" | "music_play_query" | "music_source_test"
            | "music_playlist_search" | "music_playlist_play" | "book_test"
            | "book_list" => {
                match self.bg_tx.try_send(Job::Cmd(cmd.clone(), v.clone())) {
                    Ok(()) => json!({ "ok": true, "queued": true }).to_string(),
                    Err(std::sync::mpsc::TrySendError::Full(_)) => {
                        json!({ "ok": false, "msg": "后台任务较多，请稍后再试" }).to_string()
                    }
                    Err(std::sync::mpsc::TrySendError::Disconnected(_)) => {
                        json!({ "ok": false, "msg": "后台任务线程未就绪" }).to_string()
                    }
                }
            }
            "remote_voice_pcm" | "book_play" => {
                let _ = self.tx.send(Job::Cmd(cmd.clone(), v.clone()));
                json!({ "ok": true, "queued": true }).to_string()
            }
            _ => json!({ "ok": false, "msg": format!("unknown command: {}", cmd) }).to_string(),
        }
    }
}
