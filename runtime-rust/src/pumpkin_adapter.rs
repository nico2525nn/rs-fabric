use std::{
    collections::{HashMap, HashSet},
    path::PathBuf,
    sync::atomic::{AtomicU64, Ordering},
    thread,
};

use crossbeam_channel::{bounded, Receiver, TryRecvError};
use pumpkin_core::math::vector2::Vector2;
use pumpkin_world::{
    chunk::ChunkData,
    coordinates::{ChunkRelativeBlockCoordinates, Height},
    level::Level,
};
use tokio::sync::mpsc::{self, error::TrySendError, Sender};
use valence::prelude::{
    ident, Added, BiomeRegistry, BlockState, Chunk, ChunkLayer, ChunkView, Client, Commands,
    DimensionTypeRegistry, Entity, GameMode, Position, Query, Res, ResMut, Resource, Server,
    UnloadedChunk, ViewDistance, VisibleChunkLayer, With,
};
use valence::spawn::IsFlat;

type ChunkCoordinates = (i32, i32);

const MAX_CHUNKS_PER_GENERATION: usize = 25;
const DEFAULT_SPAWN_POSITION: [f64; 3] = [0.5, 64.0, 0.5];

static NEXT_WORLDGEN_ID: AtomicU64 = AtomicU64::new(0);

/// Pumpkin 1.21.1's world generator and chunk model behind the 1.20.1 protocol
/// boundary. Generation and block-state conversion run on one bounded worker
/// so expensive terrain work never blocks Valence's main update loop.
#[derive(Resource)]
pub struct PumpkinChunkWorker {
    requests: Sender<Vec<ChunkCoordinates>>,
    completed: Receiver<GeneratedBatch>,
    pending: HashSet<ChunkCoordinates>,
}

struct GeneratedBatch {
    requested: Vec<ChunkCoordinates>,
    result: Result<Vec<(ChunkCoordinates, UnloadedChunk)>, String>,
}

impl Default for PumpkinChunkWorker {
    fn default() -> Self {
        let (request_sender, mut request_receiver) = mpsc::channel::<Vec<ChunkCoordinates>>(1);
        let (completed_sender, completed_receiver) = bounded::<GeneratedBatch>(0);
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .max_blocking_threads(1)
            .thread_name("pumpkin-runtime")
            .build()
            .expect("failed to start Pumpkin worker runtime");
        thread::Builder::new()
            .name("pumpkin-chunk-worker".to_owned())
            .spawn(move || {
                runtime.block_on(async move {
                    while let Some(requested) = request_receiver.recv().await {
                        let job = requested.clone();
                        let result = tokio::task::spawn_blocking(move || generate_and_adapt(&job))
                            .await
                            .unwrap_or_else(|error| {
                                Err(format!("Pumpkin blocking task failed: {error}"))
                            });
                        if completed_sender
                            .send(GeneratedBatch { requested, result })
                            .is_err()
                        {
                            break;
                        }
                    }
                });
            })
            .expect("failed to start Pumpkin chunk worker");

        Self {
            requests: request_sender,
            completed: completed_receiver,
            pending: HashSet::new(),
        }
    }
}

fn new_worldgen_level() -> Level {
    // `Level` selects its procedural generator when this path does not exist.
    // It is only a sentinel and creates no files. A fresh Level per batch also
    // drops Pumpkin's internal loaded-chunk cache after adaptation completes.
    let id = NEXT_WORLDGEN_ID.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!("rs-fabric-worldgen-{}-{id}", std::process::id()));
    assert!(
        !path.exists(),
        "Pumpkin worldgen sentinel unexpectedly exists: {}",
        path.display()
    );
    Level::from_root_folder(PathBuf::from(path))
}

fn generate_and_adapt(
    coordinates: &[ChunkCoordinates],
) -> Result<Vec<(ChunkCoordinates, UnloadedChunk)>, String> {
    if coordinates.is_empty() {
        return Ok(Vec::new());
    }
    let requested: HashSet<_> = coordinates.iter().copied().collect();
    if requested.len() != coordinates.len() {
        return Err("Pumpkin chunk request contains duplicate coordinates".to_owned());
    }

    let positions: Vec<_> = coordinates
        .iter()
        .map(|(x, z)| Vector2::new(*x, *z))
        .collect();
    let level = new_worldgen_level();
    let (sender, mut receiver) = mpsc::channel(positions.len());
    level.fetch_chunks(&positions, sender, false);

    let mut seen = HashSet::with_capacity(positions.len());
    let mut chunks = Vec::with_capacity(positions.len());
    for _ in &positions {
        let data = receiver
            .blocking_recv()
            .ok_or_else(|| "Pumpkin stopped before returning a requested chunk".to_owned())?
            .map_err(|error| format!("Pumpkin failed to generate a chunk: {error}"))?;
        let coordinate = (data.position.x, data.position.z);
        if !requested.contains(&coordinate) {
            return Err(format!("Pumpkin returned unrequested chunk {coordinate:?}"));
        }
        if !seen.insert(coordinate) {
            return Err(format!(
                "Pumpkin returned chunk {coordinate:?} more than once"
            ));
        }
        let chunk = adapt_chunk(&data)
            .map_err(|error| format!("failed to adapt Pumpkin chunk {coordinate:?}: {error}"))?;
        chunks.push((coordinate, chunk));
    }

    if seen != requested {
        let missing: Vec<_> = requested.difference(&seen).copied().collect();
        return Err(format!("Pumpkin omitted requested chunks {missing:?}"));
    }

    Ok(chunks)
}

/// Streams the Pumpkin-derived terrain needed by each client's view.
pub fn stream_visible_chunks(
    mut clients: Query<(&Position, &ViewDistance, &mut ChunkLayer), With<Client>>,
    mut worker: ResMut<PumpkinChunkWorker>,
) {
    let mut generated = HashMap::new();
    loop {
        match worker.completed.try_recv() {
            Ok(batch) => {
                for requested in batch.requested {
                    worker.pending.remove(&requested);
                }
                match batch.result {
                    Ok(chunks) => generated.extend(chunks),
                    Err(error) => panic!("Pumpkin chunk worker failed: {error}"),
                }
            }
            Err(TryRecvError::Empty) => break,
            Err(TryRecvError::Disconnected) => panic!("Pumpkin chunk worker stopped"),
        }
    }

    let mut needed = HashSet::new();
    for (position, view_distance, mut layer) in &mut clients {
        let desired: HashSet<_> = ChunkView::new(position.0.into(), view_distance.get())
            .iter()
            .collect();

        layer.retain_chunks(|chunk_pos, _| desired.contains(&chunk_pos));

        for chunk_pos in desired {
            let coordinates = (chunk_pos.x, chunk_pos.z);
            if layer.chunk(chunk_pos).is_some() {
                continue;
            }

            if let Some(chunk) = generated.get(&coordinates) {
                layer.insert_chunk(coordinates, chunk.clone());
            } else if !worker.pending.contains(&coordinates) {
                needed.insert(coordinates);
            }
        }
    }

    let batch: Vec<_> = needed.into_iter().take(MAX_CHUNKS_PER_GENERATION).collect();
    if batch.is_empty() {
        return;
    }

    match worker.requests.try_send(batch.clone()) {
        Ok(()) => worker.pending.extend(batch),
        Err(TrySendError::Full(_)) => {
            // The single queued slot is occupied; retry after the worker
            // finishes its current batch instead of blocking the update loop.
        }
        Err(TrySendError::Closed(_)) => panic!("Pumpkin chunk worker stopped"),
    }
}

/// Creates a Valence 1.20.1 chunk from one Pumpkin 1.21.1 chunk.
///
/// Only the pinned Pumpkin generator's common terrain states are accepted.
/// Unknown IDs fail closed so a registry change cannot silently put incorrect
/// blocks into the 1.20.1 client world.
pub fn adapt_chunk(data: &ChunkData) -> Result<UnloadedChunk, String> {
    let mut chunk = UnloadedChunk::with_height(384);

    for y in 0..384u16 {
        for z in 0..16u8 {
            for x in 0..16u8 {
                let state_id = data
                    .blocks
                    .get_block(ChunkRelativeBlockCoordinates {
                        x: x.into(),
                        y: Height::from_absolute(y),
                        z: z.into(),
                    })
                    .get_id();
                let state = pumpkin_state_to_valence(state_id)?;
                if state != BlockState::AIR {
                    chunk.set_block_state(u32::from(x), u32::from(y), u32::from(z), state);
                }
            }
        }
    }

    Ok(chunk)
}

fn pumpkin_state_to_valence(state_id: u16) -> Result<BlockState, String> {
    match state_id {
        0 => Ok(BlockState::AIR),
        1 => Ok(BlockState::STONE),
        9 => Ok(BlockState::GRASS_BLOCK),
        10 => Ok(BlockState::DIRT),
        79 => Ok(BlockState::BEDROCK),
        other => Err(format!(
            "unsupported Pumpkin block state {other} from the pinned 1.21.1 generator"
        )),
    }
}

/// Adds one empty chunk layer for each new client. The streaming system fills
/// that layer from Pumpkin on the next update.
pub fn initialize_clients(
    mut clients: Query<
        (
            Entity,
            &mut VisibleChunkLayer,
            &mut IsFlat,
            &mut GameMode,
            &mut Position,
            &mut ViewDistance,
        ),
        Added<Client>,
    >,
    server: Res<Server>,
    dimensions: Res<DimensionTypeRegistry>,
    biomes: Res<BiomeRegistry>,
    mut commands: Commands,
) {
    for (entity, mut visible_layer, mut is_flat, mut game_mode, mut position, mut view_distance) in
        &mut clients
    {
        visible_layer.0 = entity;
        is_flat.0 = false;
        *game_mode = GameMode::Survival;
        position.set(DEFAULT_SPAWN_POSITION);
        view_distance.set(2);

        let layer = ChunkLayer::new(ident!("overworld"), &dimensions, &biomes, &server);
        commands.entity(entity).insert(layer);
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use pumpkin_core::math::vector2::Vector2;
    use pumpkin_world::coordinates::{ChunkRelativeBlockCoordinates, Height};
    use valence::prelude::{BlockState, Chunk};

    use super::{
        generate_and_adapt, new_worldgen_level, ChunkCoordinates, PumpkinChunkWorker,
        DEFAULT_SPAWN_POSITION,
    };

    fn generate_on_tokio_blocking_thread<T: Send + 'static>(
        job: impl FnOnce() -> T + Send + 'static,
    ) -> T {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .max_blocking_threads(1)
            .build()
            .unwrap();
        runtime
            .block_on(async { tokio::task::spawn_blocking(job).await })
            .unwrap()
    }

    fn generate_and_adapt_for_test(
        coordinates: &[ChunkCoordinates],
    ) -> Vec<(ChunkCoordinates, super::UnloadedChunk)> {
        let coordinates = coordinates.to_vec();
        generate_on_tokio_blocking_thread(move || generate_and_adapt(&coordinates).unwrap())
    }

    #[test]
    fn pinned_pumpkin_terrain_maps_into_the_763_chunk_registry() {
        let mut chunks = generate_and_adapt_for_test(&[(0, 0)]);
        let (_, chunk) = chunks.remove(0);

        assert_eq!(chunk.height(), 384);
        assert_eq!(chunk.block_state(0, 0, 0), BlockState::BEDROCK);
        assert_eq!(chunk.block_state(0, 126, 0), BlockState::DIRT);
        assert_eq!(chunk.block_state(0, 127, 0), BlockState::GRASS_BLOCK);
        assert_eq!(chunk.block_state(0, 128, 0), BlockState::AIR);

        let valence_min_y = -64;
        let spawn_floor_index = (DEFAULT_SPAWN_POSITION[1] as i32 - valence_min_y - 1) as u32;
        assert_eq!(
            chunk.block_state(0, spawn_floor_index, 0),
            BlockState::GRASS_BLOCK
        );
        assert_eq!(
            chunk.block_state(0, spawn_floor_index + 1, 0),
            BlockState::AIR
        );
    }

    #[test]
    fn generator_source_exposes_only_the_states_mapped_by_this_adapter() {
        let source = generate_on_tokio_blocking_thread(|| {
            let level = new_worldgen_level();
            let (sender, mut receiver) = tokio::sync::mpsc::channel(1);
            level.fetch_chunks(&[Vector2::new(0, 0)], sender, false);
            receiver.blocking_recv().unwrap().unwrap()
        });
        for y in 0..384u16 {
            for z in 0..16u8 {
                for x in 0..16u8 {
                    let id = source
                        .blocks
                        .get_block(ChunkRelativeBlockCoordinates {
                            x: x.into(),
                            y: Height::from_absolute(y),
                            z: z.into(),
                        })
                        .get_id();
                    assert!(
                        matches!(id, 0 | 1 | 9 | 10 | 79),
                        "unexpected state id {id}"
                    );
                }
            }
        }
    }

    #[test]
    fn worker_generates_and_adapts_chunks_off_the_update_thread() {
        let worker = PumpkinChunkWorker::default();
        worker.requests.try_send(vec![(0, 0)]).unwrap();
        let batch = worker
            .completed
            .recv_timeout(Duration::from_secs(30))
            .expect("chunk worker did not return within 30 seconds");
        assert_eq!(batch.requested, [(0, 0)]);
        let chunks = batch.result.unwrap();
        assert_eq!(chunks.len(), 1);
        assert_eq!(chunks[0].0, (0, 0));
        assert_eq!(chunks[0].1.block_state(0, 127, 0), BlockState::GRASS_BLOCK);
    }
}
