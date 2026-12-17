"""One-time migration from this workstation, never run by joining members."""
import local_ble_server as local
from motion_cloud import Cloud
from team_sync import Team, initialize


def main():
    cloud = Cloud()
    data = local.load_settings()
    pairs = {k: v for k, v in data["pairings"].items() if k in data["roster"]["numbers"]}
    print("motion_collection", cloud.library, len(data["roster"]["numbers"]), "台 M5", len(pairs), "组配对")
    confirm = input("初始化共享配置，请核对并输入资料库 ID，回车取消 ").strip()
    if confirm != cloud.library:
        return
    saved = initialize(cloud, data, pairs)
    team = Team()
    synced = team.sync()
    if synced["revision"] != saved["revision"] or synced["pairings"] != saved["pairings"]:
        raise RuntimeError("云盘设置回读不一致，请核对")
    print("共享配置已保存并回读核验")


if __name__ == "__main__":
    main()
