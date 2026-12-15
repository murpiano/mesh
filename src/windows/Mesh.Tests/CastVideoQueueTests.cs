using Mesh.Core;

namespace Mesh.Tests;

public class CastVideoQueueTests
{
    private static CastFrame Frame(CastFrameType type, long timestamp = 1_000_000, byte value = 1) =>
        new(type, timestamp, new byte[] { value });

    private static async Task<CastFrame> Read(CastVideoQueue queue)
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        return await queue.ReadAsync(timeout.Token);
    }

    [Fact]
    public async Task ResumeDiscardsOldFramesAndWaitsForAnIndependentPicture()
    {
        var queue = new CastVideoQueue();
        var config = Frame(CastFrameType.VideoConfig, 0);
        queue.Enqueue(config);
        queue.Enqueue(Frame(CastFrameType.VideoKey));
        queue.Enqueue(Frame(CastFrameType.VideoDelta));
        queue.WaitForKeyframe();
        queue.Enqueue(Frame(CastFrameType.VideoDelta, 2_000_000));
        Assert.False(queue.HasFrames);
        var resumed = Frame(CastFrameType.VideoKey, 3_000_000);
        queue.Enqueue(resumed);
        Assert.Equal(config, await Read(queue));
        Assert.Equal(resumed, await Read(queue));
    }

    [Fact]
    public async Task ConfigurationWithZeroTimestampDoesNotMakeFirstPicturesStale()
    {
        var queue = new CastVideoQueue();
        var config = Frame(CastFrameType.VideoConfig, 0);
        var key = Frame(CastFrameType.VideoKey);
        var delta = Frame(CastFrameType.VideoDelta, 1_030_000);
        queue.Enqueue(config);
        queue.Enqueue(key);
        queue.Enqueue(delta);

        Assert.Equal(config, await Read(queue));
        Assert.Equal(key, await Read(queue));
        Assert.Equal(delta, await Read(queue));
        Assert.False(queue.HasFrames);
    }

    [Fact]
    public async Task FrameOverflowWaitsForNextKeyframeAndReplaysConfiguration()
    {
        var queue = new CastVideoQueue();
        var config = Frame(CastFrameType.VideoConfig, 0);
        queue.Enqueue(config);
        queue.Enqueue(Frame(CastFrameType.VideoKey));
        for (var i = 1; i <= 20; i++)
            queue.Enqueue(Frame(CastFrameType.VideoDelta, 1_000_000 + i * 1_000));

        Assert.False(queue.HasFrames);
        Assert.True(queue.DroppedFrames > 0);
        var latest = Frame(CastFrameType.VideoKey, 2_000_000);
        queue.Enqueue(latest);
        Assert.Equal(config, await Read(queue));
        Assert.Equal(latest, await Read(queue));
        Assert.False(queue.HasFrames);
    }

    [Fact]
    public async Task DurationLimitAlsoBoundsSlowFrameRates()
    {
        var queue = new CastVideoQueue();
        queue.Enqueue(Frame(CastFrameType.VideoConfig, 0));
        queue.Enqueue(Frame(CastFrameType.VideoKey));
        await Read(queue);
        await Read(queue);
        queue.Enqueue(Frame(CastFrameType.VideoDelta, 1_100_000));
        queue.Enqueue(Frame(CastFrameType.VideoDelta, 1_400_001));
        Assert.False(queue.HasFrames);

        queue.Enqueue(Frame(CastFrameType.VideoKey, 1_500_000));
        Assert.Equal(CastFrameType.VideoConfig, (await Read(queue)).Type);
        Assert.Equal(1_500_000, (await Read(queue)).TimestampUs);
    }

    [Fact]
    public async Task LatestKeyframeReplacesPendingOldGop()
    {
        var queue = new CastVideoQueue();
        queue.Enqueue(Frame(CastFrameType.VideoConfig, 0));
        queue.Enqueue(Frame(CastFrameType.VideoKey));
        queue.Enqueue(Frame(CastFrameType.VideoDelta, 1_030_000));
        var latest = Frame(CastFrameType.VideoKey, 2_000_000);
        queue.Enqueue(latest);

        Assert.Equal(CastFrameType.VideoConfig, (await Read(queue)).Type);
        Assert.Equal(latest, await Read(queue));
        Assert.False(queue.HasFrames);
    }

    [Fact]
    public async Task EncoderRestartDiscardsOldFramesAndUsesNewConfiguration()
    {
        var queue = new CastVideoQueue();
        queue.Enqueue(Frame(CastFrameType.VideoConfig, 0));
        queue.Enqueue(Frame(CastFrameType.VideoKey));
        var config = Frame(CastFrameType.VideoConfig, 0, 2);
        queue.Enqueue(config);
        queue.Enqueue(Frame(CastFrameType.VideoDelta));
        queue.Enqueue(Frame(CastFrameType.VideoKey, 2_000_000));

        Assert.Equal(config, await Read(queue));
        Assert.Equal(2_000_000, (await Read(queue)).TimestampUs);
        Assert.False(queue.HasFrames);
    }

    [Fact]
    public async Task EmptyQueueCanBeCancelledAndWakesForANewKeyframe()
    {
        var queue = new CastVideoQueue();
        queue.Enqueue(Frame(CastFrameType.VideoDelta));
        queue.Enqueue(Frame(CastFrameType.AudioData));
        using (var cancel = new CancellationTokenSource())
        {
            var waiting = queue.ReadAsync(cancel.Token).AsTask();
            Assert.False(waiting.IsCompleted);
            cancel.Cancel();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => waiting);
        }
        var read = Read(queue);
        queue.Enqueue(Frame(CastFrameType.VideoKey));
        Assert.Equal(CastFrameType.VideoKey, (await read).Type);
    }
}
