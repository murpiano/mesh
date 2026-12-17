using System.Threading.Channels;

namespace Mesh.Core;

/// <summary>
/// Keeps live video bounded when decoding falls behind. H.264 delta frames depend on earlier
/// frames, so overflow discards the rest of that GOP and resumes at the next keyframe.
/// </summary>
public sealed class CastVideoQueue
{
    private const int MaxFrames = 8;
    private const long MaxDurationUs = 200_000;
    private readonly object _gate = new();
    private readonly Queue<CastFrame> _frames = new();
    private readonly Channel<bool> _ready = Channel.CreateBounded<bool>(1);
    private CastFrame? _configuration;
    private bool _waitingForKeyframe = true;
    private long _droppedFrames;

    public bool HasFrames { get { lock (_gate) return _frames.Count > 0; } }
    public long DroppedFrames { get { lock (_gate) return _droppedFrames; } }

    public void WaitForKeyframe()
    {
        lock (_gate) { DiscardPending(); _waitingForKeyframe = true; }
    }

    public void Enqueue(CastFrame frame)
    {
        lock (_gate)
        {
            if (frame.Type == CastFrameType.VideoConfig)
            {
                _configuration = frame;
                DiscardPending();
                _waitingForKeyframe = true;
                return;
            }
            if (frame.Type == CastFrameType.VideoJpeg)
            {
                DiscardPending();
                _frames.Enqueue(frame);
                _ready.Writer.TryWrite(true);
                return;
            }
            if (frame.Type == CastFrameType.VideoKey)
            {
                // A new independently decodable frame can replace any pending old pictures.
                if (_frames.Count > 0) { DiscardPending(); _waitingForKeyframe = true; }
                if (_waitingForKeyframe && _configuration != null) _frames.Enqueue(_configuration);
                _waitingForKeyframe = false;
            }
            else if (frame.Type == CastFrameType.VideoDelta)
            {
                if (_waitingForKeyframe) { _droppedFrames++; return; }
                if (_frames.Count >= MaxFrames ||
                    (_frames.FirstOrDefault(f => f.Type != CastFrameType.VideoConfig) is { } oldest &&
                        frame.TimestampUs - oldest.TimestampUs > MaxDurationUs))
                {
                    DiscardPending();
                    _waitingForKeyframe = true;
                    _droppedFrames++;
                    return;
                }
            }
            else return; // audio does not enter the video decoder

            _frames.Enqueue(frame);
            _ready.Writer.TryWrite(true);
        }
    }

    public async ValueTask<CastFrame> ReadAsync(CancellationToken cancellationToken)
    {
        while (true)
        {
            cancellationToken.ThrowIfCancellationRequested();
            lock (_gate)
                if (_frames.TryDequeue(out var frame)) return frame;
            await _ready.Reader.ReadAsync(cancellationToken);
        }
    }

    private void DiscardPending()
    {
        _droppedFrames += _frames.Count;
        _frames.Clear();
    }
}
