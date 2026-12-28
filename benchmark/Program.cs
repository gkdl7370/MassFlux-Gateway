using System.Diagnostics;
using System.Net.Sockets;
using System.Text;
using SimpleIoT.Gateway.Core;

const string sink = "http://127.0.0.1:18088";
if (args.FirstOrDefault() == "baseline")
{
    Console.SetOut(TextWriter.Null);
    new GatewayEngine().Start(18089, sink + "/api/telemetry", new());
    await Task.Delay(Timeout.Infinite);
    return;
}
var builder = WebApplication.CreateBuilder();
builder.Logging.ClearProviders();
var app = builder.Build();
var received = new long[1572865];
var sent = new long[received.Length];
var signals = new TaskCompletionSource?[received.Length];
int duplicates = 0, invalid = 0, next = 0;
void Accept(Sample s)
{
    int id = (int)s.ValueX;
    if (id <= 0 || id >= received.Length || s.DeviceId != "BENCH00001" || s.ValueY != -id)
        Interlocked.Increment(ref invalid);
    else if (Interlocked.CompareExchange(ref received[id], Stopwatch.GetTimestamp(), 0) != 0)
        Interlocked.Increment(ref duplicates);
    else signals[id]?.TrySetResult();
}
app.MapPost("/api/telemetry", (Sample s) => Accept(s));
app.MapPost("/api/telemetry/batch", (Sample[] samples) => {
    foreach (var sample in samples) Accept(sample);
});
app.Urls.Add(sink);
await app.StartAsync();
Console.WriteLine("engine,round,batch,sent,valid,pps,p50_ms,p95_ms,p99_ms");
foreach (var engine in new[]{"CSharp", "Netty", "Batch"})
{
    bool cs = engine == "CSharp";
    var command = cs ? new ProcessStartInfo(Environment.ProcessPath!, "baseline")
        : new ProcessStartInfo(args.Single(), "-jar target/gateway-0.0.1-SNAPSHOT.jar --gateway.port=18089 --server.port=0 --api.server.url=" + sink + " --logging.level.root=ERROR");
    command.UseShellExecute = false;
    if (engine == "Batch") command.Arguments += " --gateway.batch-size=32";
    command.RedirectStandardOutput = true;
    using var process = Process.Start(command)!;
    process.OutputDataReceived += (_, line) => {
        if (line.Data?.Contains("ERROR") == true) Console.Error.WriteLine(line.Data);
    };
    process.BeginOutputReadLine();
    var clients = new List<TcpClient>();
    try
    {
        var startup = Stopwatch.StartNew();
        for (int i = 0; i < 32; )
        {
            if (process.HasExited || startup.Elapsed.TotalSeconds > 45) throw new Exception("Gateway startup failed");
            var client = new TcpClient { NoDelay = true };
            try { await client.ConnectAsync("127.0.0.1", 18089); }
            catch (SocketException) { client.Dispose(); await Task.Delay(150); continue; }
            clients.Add(client);
            i++;
        }
        await Task.Delay(300);
        foreach (var batch in new[]{1, 4})
        for (int round = 0; round <= 5; round++)
        {
            int first = next + 1;
            long start = Stopwatch.GetTimestamp();
            await Task.WhenAll(clients.Select(async client =>
            {
                var bytes = new byte[40 * batch];
                for (int j = 0; j < batch; j++)
                {
                    bytes[j*40] = 2;
                    Encoding.ASCII.GetBytes("01").CopyTo(bytes, j*40+1);
                    Encoding.ASCII.GetBytes("BENCH00001").CopyTo(bytes, j*40+8);
                }
                for (int i = 0; i < (round == 0 ? 3072 : 1024) / batch; i++)
                {
                    int offset = Interlocked.Add(ref next, batch) - batch + 1;
                    var signal = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
                    signals[offset] = signal;
                    for (int j = 0; j < batch; j++)
                    {
                        BitConverter.TryWriteBytes(bytes.AsSpan(j*40+24), (float)(offset+j));
                        BitConverter.TryWriteBytes(bytes.AsSpan(j*40+28), (float)-(offset+j));
                        sent[offset+j] = Stopwatch.GetTimestamp();
                    }
                    await client.GetStream().WriteAsync(bytes);
                    // Single-frame runs are closed loop. For bursts, pace on first receipt.
                    await signal.Task.WaitAsync(TimeSpan.FromSeconds(10));
                    signals[offset] = null;
                }
            }));
            await Task.Delay(500);
            var ids = Enumerable.Range(first, next-first+1).Where(i => received[i]!=0).ToArray();
            var lat = ids.Select(i => Stopwatch.GetElapsedTime(sent[i], received[i]).TotalMilliseconds).Order().ToArray();
            double pct(double p) => lat[(int)Math.Ceiling(lat.Length*p)-1];
            double seconds = Stopwatch.GetElapsedTime(start, ids.Max(i => received[i])).TotalSeconds;
            if (round > 0)
                Console.WriteLine(FormattableString.Invariant($"{engine},{round},{batch},{next-first+1},{ids.Length},{ids.Length/seconds:F1},{pct(.5):F3},{pct(.95):F3},{pct(.99):F3}"));
        }
    }
    finally
    {
        clients.ForEach(c => c.Dispose());
        if (!process.HasExited) process.Kill(entireProcessTree: true);
        await process.WaitForExitAsync();
    }
}
Console.Error.WriteLine($"duplicates={duplicates} invalid={invalid}");
await app.StopAsync();
record Sample(string DeviceId, float ValueX, float ValueY);
