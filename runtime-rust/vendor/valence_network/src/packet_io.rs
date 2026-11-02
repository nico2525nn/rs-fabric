use std::io::ErrorKind;
use std::sync::Arc;
use std::time::Instant;
use std::{io, mem};

use anyhow::bail;
use bytes::BytesMut;
use tokio::io::{AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::Semaphore;
use tokio::task::JoinHandle;
use tracing::{debug, warn};
use valence_protocol::CompressionThreshold;
use valence_server::client::{ClientBundleArgs, ClientConnection, ReceivedPacket};
use valence_server::protocol::decode::PacketFrame;
use valence_server::protocol::{Decode, Encode, Packet, PacketDecoder, PacketEncoder};

use crate::byte_channel::{byte_channel, ByteReceiver, ByteSender, TrySendError};
use crate::{CleanupOnDrop, NewClientInfo};

pub(crate) struct PacketIo {
    stream: TcpStream,
    enc: PacketEncoder,
    dec: PacketDecoder,
    frame: PacketFrame,
}

const READ_BUF_SIZE: usize = 4096;

impl PacketIo {
    pub(crate) fn new(stream: TcpStream, enc: PacketEncoder, dec: PacketDecoder) -> Self {
        Self {
            stream,
            enc,
            dec,
            frame: PacketFrame {
                id: -1,
                body: BytesMut::new(),
            },
        }
    }

    pub(crate) async fn send_packet<P>(&mut self, pkt: &P) -> anyhow::Result<()>
    where
        P: Packet + Encode,
    {
        self.enc.append_packet(pkt)?;
        let bytes = self.enc.take();
        self.stream.write_all(&bytes).await?;
        Ok(())
    }

    pub(crate) async fn recv_packet<'a, P>(&'a mut self) -> anyhow::Result<P>
    where
        P: Packet + Decode<'a>,
    {
        loop {
            if let Some(frame) = self.dec.try_next_packet()? {
                self.frame = frame;

                return self.frame.decode();
            }

            self.dec.reserve(READ_BUF_SIZE);
            let mut buf = self.dec.take_capacity();

            if self.stream.read_buf(&mut buf).await? == 0 {
                return Err(io::Error::from(ErrorKind::UnexpectedEof).into());
            }

            // This should always be an O(1) unsplit because we reserved space earlier and
            // the call to `read_buf` shouldn't have grown the allocation.
            self.dec.queue_bytes(buf);
        }
    }

    #[allow(dead_code)]
    pub(crate) fn set_compression(&mut self, threshold: CompressionThreshold) {
        self.enc.set_compression(threshold);
        self.dec.set_compression(threshold);
    }

    pub(crate) fn enable_encryption(&mut self, key: &[u8; 16]) {
        self.enc.enable_encryption(key);
        self.dec.enable_encryption(key);
    }

    pub(crate) fn into_client_args(
        mut self,
        info: NewClientInfo,
        incoming_byte_limit: usize,
        outgoing_byte_limit: usize,
        cleanup: CleanupOnDrop,
    ) -> ClientBundleArgs {
        let (incoming_sender, incoming_receiver) = flume::unbounded();

        let incoming_byte_limit = incoming_byte_limit.min(Semaphore::MAX_PERMITS);

        let recv_sem = Arc::new(Semaphore::new(incoming_byte_limit));
        let recv_sem_clone = recv_sem.clone();

        let (mut reader, writer) = self.stream.into_split();

        let reader_task = tokio::spawn(async move {
            let mut buf = BytesMut::new();

            loop {
                let frame = match self.dec.try_next_packet() {
                    Ok(Some(frame)) => frame,
                    Ok(None) => {
                        // Incomplete packet. Need more data.

                        buf.reserve(READ_BUF_SIZE);
                        match reader.read_buf(&mut buf).await {
                            Ok(0) => break, // Reader is at EOF.
                            Ok(_) => {}
                            Err(e) => {
                                debug!("error reading data from stream: {e}");
                                break;
                            }
                        }

                        self.dec.queue_bytes(buf.split());

                        continue;
                    }
                    Err(e) => {
                        warn!("error decoding packet frame: {e:#}");
                        break;
                    }
                };

                let timestamp = Instant::now();

                // Estimate memory usage of this packet.
                let cost = mem::size_of::<ReceivedPacket>() + frame.body.len();

                if cost > incoming_byte_limit {
                    debug!(
                        cost,
                        incoming_byte_limit,
                        "cost of received packet is greater than the incoming memory limit"
                    );
                    // We would never acquire enough permits, so we should exit instead of getting
                    // stuck.
                    break;
                }

                // Wait until there's enough space for this packet.
                let Ok(permits) = recv_sem.acquire_many(cost as u32).await else {
                    // Semaphore closed.
                    break;
                };

                // The permits will be added back on the other side of the channel.
                permits.forget();

                let packet = ReceivedPacket {
                    timestamp,
                    id: frame.id,
                    body: frame.body.freeze(),
                };

                if incoming_sender.try_send(packet).is_err() {
                    // Channel closed.
                    break;
                }
            }
        });

        let (outgoing_sender, outgoing_receiver) = byte_channel(outgoing_byte_limit);

        let writer_task = tokio::spawn(write_outgoing_packets(writer, outgoing_receiver));

        ClientBundleArgs {
            username: info.username,
            uuid: info.uuid,
            ip: info.ip,
            properties: info.properties.0,
            conn: Box::new(RealClientConnection {
                send: outgoing_sender,
                recv: incoming_receiver,
                recv_sem: recv_sem_clone,
                reader_task,
                writer_task,
                _cleanup: cleanup,
            }),
            enc: self.enc,
        }
    }
}

async fn write_outgoing_packets<W>(mut writer: W, mut outgoing_receiver: ByteReceiver)
where
    W: AsyncWrite + Unpin,
{
    loop {
        let bytes = match outgoing_receiver.recv_async().await {
            Ok(bytes) => bytes,
            Err(error) => {
                debug!("error receiving packet data: {error}");
                break;
            }
        };

        if let Err(error) = writer.write_all(&bytes).await {
            // `write_all` may already have written a prefix of this byte stream.
            // Continuing would silently discard the rest of this frame and make
            // every later frame undecodable, so terminate and disconnect the
            // sender instead of accepting more outbound packets.
            warn!("error writing data to stream; closing client connection: {error}");
            break;
        }
    }
}

struct RealClientConnection {
    send: ByteSender,
    recv: flume::Receiver<ReceivedPacket>,
    /// Limits the amount of data queued in the `recv` channel. Each permit
    /// represents one byte.
    recv_sem: Arc<Semaphore>,
    _cleanup: CleanupOnDrop,
    reader_task: JoinHandle<()>,
    writer_task: JoinHandle<()>,
}

impl ClientConnection for RealClientConnection {
    fn try_send(&mut self, bytes: BytesMut) -> anyhow::Result<()> {
        self.ensure_writer_task_running()?;
        match self.send.try_send(bytes) {
            Ok(()) => Ok(()),
            Err(TrySendError::Full(_)) => bail!(
                "reached configured outgoing limit of {} bytes",
                self.send.limit()
            ),
            Err(TrySendError::Disconnected(_)) => bail!("client disconnected"),
        }
    }

    fn try_recv(&mut self) -> anyhow::Result<Option<ReceivedPacket>> {
        self.ensure_writer_task_running()?;
        match self.recv.try_recv() {
            Ok(packet) => {
                let cost = mem::size_of::<ReceivedPacket>() + packet.body.len();

                // Add the permits back that we removed earlier.
                self.recv_sem.add_permits(cost);

                Ok(Some(packet))
            }
            Err(flume::TryRecvError::Empty) => Ok(None),
            Err(flume::TryRecvError::Disconnected) => bail!("client disconnected"),
        }
    }

    fn len(&self) -> usize {
        self.recv.len()
    }
}

impl RealClientConnection {
    fn ensure_writer_task_running(&self) -> anyhow::Result<()> {
        if self.writer_task.is_finished() {
            bail!("client disconnected after its outbound TCP writer stopped");
        }
        Ok(())
    }
}

impl Drop for RealClientConnection {
    fn drop(&mut self) {
        self.writer_task.abort();
        self.reader_task.abort();
    }
}

#[cfg(test)]
mod tests {
    use std::{
        io,
        pin::Pin,
        sync::Arc,
        task::{Context, Poll},
        time::Duration,
    };

    use bytes::BytesMut;
    use tokio::io::AsyncWrite;
    use tokio::sync::Semaphore;
    use valence_server::client::ClientConnection;

    use super::{write_outgoing_packets, RealClientConnection};
    use crate::byte_channel::{byte_channel, TrySendError};
    use crate::CleanupOnDrop;

    struct PartialThenFailWriter {
        successful_bytes_remaining: usize,
    }

    impl AsyncWrite for PartialThenFailWriter {
        fn poll_write(
            self: Pin<&mut Self>,
            _context: &mut Context<'_>,
            bytes: &[u8],
        ) -> Poll<io::Result<usize>> {
            let this = self.get_mut();
            if this.successful_bytes_remaining == 0 {
                return Poll::Ready(Err(io::Error::new(
                    io::ErrorKind::BrokenPipe,
                    "injected partial TCP write failure",
                )));
            }

            let written = bytes.len().min(this.successful_bytes_remaining);
            this.successful_bytes_remaining -= written;
            Poll::Ready(Ok(written))
        }

        fn poll_flush(self: Pin<&mut Self>, _context: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }

        fn poll_shutdown(self: Pin<&mut Self>, _context: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
    }

    #[tokio::test]
    async fn partial_socket_write_failure_disconnects_outbound_sender() {
        let (mut sender, receiver) = byte_channel(64);
        let mut writer_task = tokio::spawn(write_outgoing_packets(
            PartialThenFailWriter {
                successful_bytes_remaining: 3,
            },
            receiver,
        ));

        sender
            .try_send(BytesMut::from(&b"complete protocol frame"[..]))
            .unwrap();

        tokio::time::timeout(Duration::from_secs(1), &mut writer_task)
            .await
            .expect("writer task did not stop after the injected socket failure")
            .expect("writer task panicked");

        assert!(matches!(
            sender.try_send(BytesMut::from(&b"next protocol frame"[..])),
            Err(TrySendError::Disconnected(_))
        ));

        let (incoming_sender, incoming_receiver) = flume::unbounded();
        let mut client = RealClientConnection {
            send: sender,
            recv: incoming_receiver,
            recv_sem: Arc::new(Semaphore::new(64)),
            _cleanup: CleanupOnDrop(None),
            reader_task: tokio::spawn(async {}),
            writer_task,
        };

        assert!(matches!(
            client.try_send(BytesMut::from(&b"later frame"[..])),
            Err(error) if error.to_string().contains("outbound TCP writer stopped")
        ));
        assert!(matches!(
            client.try_recv(),
            Err(error) if error.to_string().contains("outbound TCP writer stopped")
        ));
        drop(incoming_sender);
    }
}
