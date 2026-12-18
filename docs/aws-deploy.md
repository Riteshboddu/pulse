# Running Pulse on AWS for (almost) nothing

Two options. Option A is a real 3-machine cluster, which is what makes the distributed numbers
honest. Option B is everything on one instance, the cheapest way to show it running.

> Checked in December 2026; AWS changes its free offers, so re-check before you start:
> https://aws.amazon.com/free/ and https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-free-tier-usage.html
> New accounts (since July 2025) get a free plan of up to 6 months with $100 of credits on
> sign-up and up to $100 more. Free-tier-eligible types include t3.micro, t3.small, t4g.micro,
> t4g.small, c7i-flex.large and m7i-flex.large. When the free plan ends, the account is
> suspended unless you upgrade, so note the date. Running instances spend credits by the hour
> (and each public IPv4 address is billed too), so **stop instances whenever you are not measuring**.

## Step 0: billing alarm FIRST (5 minutes, do not skip)

1. AWS console → **Billing and Cost Management → Budgets → Create budget**.
2. Use the **Zero spend budget** template, and also a **Monthly cost budget** of $5 with an
   alert at 80%. Use an email you actually read.

## Build the jars on your laptop

A 1 GB instance is too small to run Gradle comfortably, so build locally and copy the jar:

```bash
./gradlew :pulse-server:fatJar :bench:classes
ls pulse-server/build/libs/pulse-node.jar
```

## Option A: 3 nodes on 3 instances (the real distributed setup)

1. Region **Asia Pacific (Mumbai) ap-south-1**. Launch **3 instances** in one go:
   Ubuntu Server 24.04 LTS, type **t3.small** (2 GB) or **t3.micro** (1 GB, set `-Xmx512m`),
   10 GB gp3, the same key pair.
2. Security group `pulse`:
   - SSH 22 from **My IP**
   - TCP 7001 from **My IP** (console and benchmarks)
   - TCP 7001 from the **security group itself** (source = `pulse`), so nodes reach each other
     on their private IPs.
3. Note each instance's **private** IP (e.g. 172.31.5.10, .11, .12) and public IP.
4. On each instance (replace N with 1, 2, 3 and use the private IPs):

```bash
scp -i pulse.pem pulse-server/build/libs/pulse-node.jar ubuntu@<PUBLIC_IP_N>:
ssh -i pulse.pem ubuntu@<PUBLIC_IP_N>
sudo apt-get update && sudo apt-get install -y openjdk-21-jre-headless
cat > pulse.env <<EOF2
PULSE_NODE_ID=pulse-N
PULSE_PORT=7001
PULSE_DATA_DIR=/home/ubuntu/pulse-data
PULSE_PEERS=pulse-1=http://172.31.5.10:7001,pulse-2=http://172.31.5.11:7001,pulse-3=http://172.31.5.12:7001
EOF2
sudo tee /etc/systemd/system/pulse.service >/dev/null <<EOF2
[Unit]
Description=Pulse node
After=network-online.target
[Service]
User=ubuntu
EnvironmentFile=/home/ubuntu/pulse.env
ExecStart=/usr/bin/java -Xmx512m -jar /home/ubuntu/pulse-node.jar
Restart=always
[Install]
WantedBy=multi-user.target
EOF2
sudo systemctl enable --now pulse
curl -s localhost:7001/cluster | head -20      # all three UP after the others start
```

5. From your laptop (benchmarks need the repo and Java 21):

```bash
./gradlew :bench:writeload -Pargs="--urls http://<PUB1>:7001,http://<PUB2>:7001,http://<PUB3>:7001 --seconds 60"
./gradlew :bench:queryload -Pargs="--url http://<PUB1>:7001 --load true"
./gradlew :bench:fitspeedup -Pargs="--url http://<PUB1>:7001 --load true --series 3000 --label aws-3-node"
```
   Network latency from your laptop to Mumbai is part of these numbers. For server-side
   numbers, run the benchmarks from a 4th small instance in the same subnet, or from one of the nodes.

6. Availability on real machines: `sudo systemctl stop pulse` on one node during a write
   load, then `start` it, and watch `/cluster` → `pending_hint_bytes` drain.

7. Single-node comparison: stop two nodes' services, set `PULSE_PEERS=` (empty) on one, and
   repeat the same benchmark against it.

## Option B: everything on one instance

One **m7i-flex.large** (8 GB, check it shows "Free tier eligible"), 30 GB gp3, security group
with SSH and 7001 from My IP. Then:

```bash
curl -fsSL https://get.docker.com | sudo sh && sudo usermod -aG docker ubuntu   # log out and in
git clone https://github.com/<you>/pulse.git && cd pulse
docker compose up -d --build
./scripts/demo-data.sh
```

To run the RouteForge link on AWS, start RouteForge on the same instance first, then
`docker compose -f docker-compose.yml -f docker-compose.routeforge.yml up -d --build`.

## When you are done measuring

- EC2 → Instances → **Stop** (keeps the disk; stops compute charges) or **Terminate**.
- Release any Elastic IPs you allocated; delete unattached volumes and old snapshots.
- Check Billing → Bills the next day, and quote that number, not an estimate.
