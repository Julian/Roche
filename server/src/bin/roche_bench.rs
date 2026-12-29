#[tokio::main]
async fn main() -> anyhow::Result<()> {
    roche_server::bench::main().await
}
