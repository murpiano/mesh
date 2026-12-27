using Mesh.Core;

namespace Mesh.Tests;

public sealed class ShareAccessStoreTests
{
    [Fact]
    public void SharingPermissionAndRemoteOfferSurviveRestart()
    {
        var directory = Path.Combine(Path.GetTempPath(), "mesh-sharing-" + Guid.NewGuid().ToString("N"));
        var peer = Guid.NewGuid().ToString();
        try
        {
            var store = new ShareAccessStore(directory);
            Assert.False(store.Own(peer));
            Assert.False(store.Remote(peer));
            Assert.False(store.Granted(peer));
            store.SetOwn(peer, true);
            store.SetRemote(peer, true, "Living room TV");
            var loaded = new ShareAccessStore(directory);
            Assert.True(loaded.Own(peer));
            Assert.True(loaded.Remote(peer));
            loaded.SetRemote(peer, false, "Living room TV");
            Assert.False(new ShareAccessStore(directory).Remote(peer));
            Assert.True(new ShareAccessStore(directory).Granted(peer));
            loaded.Forget(peer);
            Assert.False(new ShareAccessStore(directory).Own(peer));
            Assert.False(new ShareAccessStore(directory).Remote(peer));
            Assert.False(new ShareAccessStore(directory).Granted(peer));
        }
        finally { if (Directory.Exists(directory)) Directory.Delete(directory, true); }
    }
}
