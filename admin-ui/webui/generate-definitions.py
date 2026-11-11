#!/usr/bin/env python3
"""T-0195: generates the market admin UI's WebUI app definitions (market-admin-dev.json and
market-admin-prod.json) from one spec, so the two modes cannot drift (ADR-037: one set of tables,
panels and commands; only the `venue` source differs). Edit this file, not the JSON, then run
`python3 admin-ui/webui/generate-definitions.py`; AppDefinitionTest validates the output."""
import copy
import json
import os

OUT = os.path.dirname(os.path.abspath(__file__)) + "/"
S,I,F,B,T="string","int64","float64","bool","timestamp"
def cols(*pairs): return [{"id":a,"type":b} for a,b in pairs]
book_cols=[("instrumentId",I),("bidLevels",I),("askLevels",I)]
for side in ("bid","ask"):
    for n in range(1,11):
        book_cols += [(f"{side}{n}Px",S),(f"{side}{n}Qty",I)]
# T-0290 (ADR 046): prices are decimal strings (row v2), held exactly to 9 decimals.
ENV=[("v",I),("srcSeq",I),("ts",I)]
tables=[
 ("feed-status",["feed"],[("feed",S),("sinkAccepting",B),("lastCommitTs",I),("projectionErrors",I)]
   +[(f"{s}{f}",t) for s in ("commandLog","adminBroadcast","eventLog","bookChanged") for f,t in (("Open",B),("Pos",I),("Lag",I),("Gap",B))]),
 ("instruments",["id"],[("id",I),("symbol",S),("groupId",S),("tradingMode",S),("tick",S),("lotSize",I),("lowestPrice",S),("highestPrice",S),("minQty",I),("maxQty",I),("maxOrderSize",I),("priceBandEnabled",B),("priceBandWidthBps",I),("halted",B),("suspended",B)]),
 ("instrument-status",["instrumentId"],[("instrumentId",I),("tradingState",S),("subPhase",S),("halted",B),("suspended",B),("auction",B),("referencePrice",S),("referencePriceSource",S)]),
 ("instrument-groups",["groupId"],[("groupId",S),("name",S),("rfqMinDealers",I),("rfqDealersPerRequestMin",I),("rfqDealersPerRequestMax",I),("rfqDisclosure",S),("rfqAnonymousMinDealers",I),("rfqDealerFeedback",S),("rfqShowSizeToDealers",B),("rfqMinQuoteSize",I),("rfqQuoteLife",S),("sessionTypeEligibility",S)]),
 ("firms",["id"],[("id",I),("name",S),("smpEnabled",B),("suspended",B)]),
 ("accounts",["id"],[("id",I),("firmId",I),("name",S),("closed",B),("maxOrderNotional",I),("maxOpenExposure",I),("maxDailyQty",I),("maxDailyNotional",I)]),
 ("sessions",["sessionKey"],[("sessionKey",S),("senderCompId",S),("targetCompId",S),("firmId",I),("sessionType",S),("cancelOnDisconnect",B),("removed",B)]),
 ("config",["name"],[("name",S),("value",S),("type",S),("mutability",S),("takesEffect",S),("requiredRole",S)]),
 ("kill-switch",["blockKey"],[("blockKey",S),("scope",S),("targetId",I),("confirmed",B),("commandSeq",I)]),
 ("book",["instrumentId"],book_cols),
 ("trade-stats",["instrumentId"],[("instrumentId",I),("tradeCount",I),("volume",I),("vwap",S),("lastPx",S),("lastQty",I)]),
]
def table_defs(prod):
    out=[]
    for tid,key,c in tables:
        d={"id":tid,"type":"source","source":"venue","key":key,"columns":cols(*(c+ENV))}
        if prod:
            d["sourceOptions"]={"topic":"market.${VENUE_ID}.state."+tid}
        out.append(d)
    return out
R={"id":"reason","type":"string","required":True,"title":"Reason"}
def cmd(cid,title,params,guidance):
    return {"id":cid,"title":title,"source":"market-admin","timeoutMs":10000,
            "unknownOutcomeGuidance":guidance,"params":params+[R]}
def p(pid,typ,title): return {"id":pid,"type":typ,"required":True,"title":title}
G_STATE="Check the panel before retrying — the change may already have been applied."
commands=[
 cmd("market.trading.halt","Halt Trading",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.trading.resume","Resume Trading",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.trading.resume-auction","Resume via Auction",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.trading.suspend","Suspend Trading",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.trading.unsuspend","Unsuspend Trading",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.trading.trigger-auction","Trigger Intraday Auction",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.instrument.halt","Halt Order Entry (pre-trade)",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.instrument.resume","Resume Order Entry (pre-trade)",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.instrument.suspend","Suspend Instrument (pre-trade)",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.instrument.unsuspend","Unsuspend Instrument (pre-trade)",[p("instrumentId",I,"Instrument id")],G_STATE),
 cmd("market.firm.suspend","Suspend Firm",[p("firmId",I,"Firm id")],G_STATE),
 cmd("market.firm.resume","Resume Firm",[p("firmId",I,"Firm id")],G_STATE),
 cmd("market.account.close","Close Account",[p("accountId",I,"Account id")],G_STATE),
 cmd("market.session.remove","Remove Session",[p("senderCompId",S,"SenderCompID"),p("targetCompId",S,"TargetCompID")],G_STATE),
 cmd("market.config.set","Set Config",[p("key",S,"Key"),p("value",S,"Value")],G_STATE),
 cmd("market.config.reset","Reset Config",[p("key",S,"Key")],G_STATE),
 cmd("market.kill-switch.session","Kill Switch: Session",[p("compId",S,"Participant SenderCompID")],"Check Kill Switches before retrying — the block may already be in place."),
 cmd("market.kill-switch.firm","Kill Switch: Firm",[p("firmId",I,"Firm id")],"Check Kill Switches before retrying — the block may already be in place."),
 cmd("market.kill-switch.account","Kill Switch: Account",[p("accountId",I,"Account id")],"Check Kill Switches before retrying — the block may already be in place."),
 cmd("market.kill-switch.session.unblock","Unblock Session",[p("compId",S,"Participant SenderCompID")],"Check Kill Switches before retrying — the block may already be lifted."),
 cmd("market.kill-switch.firm.unblock","Unblock Firm",[p("firmId",I,"Firm id")],"Check Kill Switches before retrying — the block may already be lifted."),
 cmd("market.kill-switch.account.unblock","Unblock Account",[p("accountId",I,"Account id")],"Check Kill Switches before retrying — the block may already be lifted."),
]
def action(name,label,command,bind,order):
    return {"name":name,"label":label,"placement":"context","target":{"command":command,"bind":bind,"mode":"form"},
            "menuLocation":label,"menuGroup":"1_row","menuOrder":order}
def colref(ids,**over):
    return [dict({"ref":c},**over.get(c,{})) for c in ids]
def table_view(vid,table,columns,sort,actions=None,**extra):
    cfg={"columns":columns,"defaultSort":[{"column":sort,"dir":"asc"}],"userFilter":True,"search":True}
    if actions: cfg["rowActions"]=actions
    cfg.update(extra)
    return {"id":vid,"type":"table","table":table,"config":cfg}
FEED_COLS=colref(["sinkAccepting","commandLogLag","adminBroadcastLag","eventLogLag","bookChangedLag",
                  "commandLogGap","adminBroadcastGap","eventLogGap","bookChangedGap","projectionErrors","lastCommitTs"])
feed_view=dict(table_view("feed","feed-status",FEED_COLS,"feed"),title="Feed health (lag, gap)")
inst=lambda iid: {"instrumentId":iid}
panels=[
 {"id":"panel.market-overview","title":"Market Overview","description":"Feed health and each instrument's trading state, with halt, resume, suspend and auction commands on the matching engine.",
  "layout":{"direction":"column","children":[
   {"size":1,"view":feed_view},
   {"size":4,"view":dict(table_view("status","instrument-status",
      colref(["instrumentId","tradingState","subPhase","halted","suspended","auction","referencePrice","referencePriceSource"],
             tradingState={"flashOnChange":True}),"instrumentId",
      [action("halt","Halt","market.trading.halt",inst("row.instrumentId"),10),
       action("resume","Resume","market.trading.resume",inst("row.instrumentId"),20),
       action("resume-auction","Resume via Auction","market.trading.resume-auction",inst("row.instrumentId"),30),
       action("suspend","Suspend","market.trading.suspend",inst("row.instrumentId"),40),
       action("unsuspend","Unsuspend","market.trading.unsuspend",inst("row.instrumentId"),50),
       action("trigger-auction","Trigger Auction","market.trading.trigger-auction",inst("row.instrumentId"),60)]),
      title="Instrument trading status")}]}},
 {"id":"panel.instruments","title":"Instruments","description":"Instrument reference data. Halt / suspend here set the pre-trade flags that reject new orders; the matching trading state is on Market Overview.",
  "view":table_view("instruments","instruments",colref([c for c,_ in tables[1][2]]),"id",
      [action("halt","Halt Order Entry","market.instrument.halt",inst("row.id"),10),
       action("resume","Resume Order Entry","market.instrument.resume",inst("row.id"),20),
       action("suspend","Suspend (pre-trade)","market.instrument.suspend",inst("row.id"),30),
       action("unsuspend","Unsuspend (pre-trade)","market.instrument.unsuspend",inst("row.id"),40)])},
 {"id":"panel.instrument-groups","title":"Instrument Groups","description":"Instrument groups.",
  "view":table_view("groups","instrument-groups",colref([c for c,_ in tables[3][2]]),"groupId")},
 {"id":"panel.firms","title":"Firms","description":"Member firms, with suspend/resume and the firm kill switch.",
  "view":table_view("firms","firms",colref([c for c,_ in tables[4][2]]),"id",
      [action("suspend","Suspend","market.firm.suspend",{"firmId":"row.id"},10),
       action("resume","Resume","market.firm.resume",{"firmId":"row.id"},20),
       action("kill","Kill Switch","market.kill-switch.firm",{"firmId":"row.id"},30),
       action("unblock","Unblock","market.kill-switch.firm.unblock",{"firmId":"row.id"},40)])},
 {"id":"panel.accounts","title":"Accounts","description":"Accounts, with close and the account kill switch.",
  "view":table_view("accounts","accounts",colref([c for c,_ in tables[5][2]]),"id",
      [action("close","Close","market.account.close",{"accountId":"row.id"},10),
       action("kill","Kill Switch","market.kill-switch.account",{"accountId":"row.id"},20),
       action("unblock","Unblock","market.kill-switch.account.unblock",{"accountId":"row.id"},30)])},
 {"id":"panel.sessions","title":"Sessions","description":"FIX sessions, with remove and the session kill switch.",
  "view":table_view("sessions","sessions",colref([c for c,_ in tables[6][2]]),"sessionKey",
      [action("remove","Remove","market.session.remove",{"senderCompId":"row.senderCompId","targetCompId":"row.targetCompId"},10),
       action("kill","Kill Switch","market.kill-switch.session",{"compId":"row.senderCompId"},20),
       action("unblock","Unblock","market.kill-switch.session.unblock",{"compId":"row.senderCompId"},30)])},
 {"id":"panel.config","title":"Runtime Config","description":"Runtime configuration, with set and reset.",
  "view":table_view("config","config",colref([c for c,_ in tables[7][2]],value={"flashOnChange":True}),"name",
      [action("set","Set","market.config.set",{"key":"row.name","value":"row.value"},10),
       action("reset","Reset","market.config.reset",{"key":"row.name"},20)])},
 {"id":"panel.kill-switch","title":"Kill Switches","description":"Active kill-switch blocks. Unblock a session from the Sessions panel (the block names the session id, the command its SenderCompID).",
  "view":table_view("blocks","kill-switch",colref([c for c,_ in tables[8][2]]),"blockKey")},
 {"id":"panel.book","title":"Order Book","description":"Top of book per instrument, conflated.",
  "view":table_view("book","book",colref(["instrumentId","bidLevels","askLevels"]
      +[f"{s}{n}{f}" for n in range(1,6) for s in ("bid","ask") for f in ("Px","Qty")],
      **{f"{s}{n}{f}":({"flashOnChange":True,"align":"right"} if f=="Px" else {"flashOnChange":True,"align":"right","format":"#,##0"}) for n in range(1,6) for s in ("bid","ask") for f in ("Px","Qty")}),"instrumentId")},
 {"id":"panel.trade-stats","title":"Trade Stats","description":"Per-instrument trade statistics, conflated.",
  "view":table_view("stats","trade-stats",colref([c for c,_ in tables[10][2]],
      tradeCount={"flashOnChange":True,"align":"right"},volume={"format":"#,##0","align":"right"},vwap={"align":"right"}),"instrumentId")},
]
def definition(prod):
    ds_venue = ({"id":"venue","plugin":"soliscode.kafka-consumer","adapterGroup":"monolith",
                 "config":{"bootstrapServers":"${KAFKA_BOOTSTRAP_SERVERS}","groupId":"market-admin-ui","autoOffsetReset":"earliest"}}
                if prod else
                {"id":"venue","plugin":"soliscode.market-venue","adapterGroup":"monolith",
                 "config":{"commandLogDir":"${MARKET_COMMAND_LOG_DIR}","eventLogDir":"${MARKET_EVENT_LOG_DIR}",
                           "adminBroadcastDir":"${MARKET_ADMIN_BROADCAST_DIR}","adminRestBaseUrl":"${MARKET_ADMIN_URL}",
                           "adminApiKey":"${MARKET_ADMIN_KEY}"}})
    return {"metadataVersion":"1.18",
            "app":{"id":"market-admin","version":"1.0.0","title":"SolisCode Market Admin" + ("" if prod else " (dev)")},
            "dataSources":[ds_venue,{"id":"market-admin","plugin":"soliscode.market-admin","adapterGroup":"monolith",
                           "config":{"adminRestBaseUrl":"${MARKET_ADMIN_URL}","adminApiKey":"${MARKET_ADMIN_KEY}"}}],
            "tables":table_defs(prod),"panels":copy.deepcopy(panels),"commands":copy.deepcopy(commands)}
for name,prod in (("market-admin-dev.json",False),("market-admin-prod.json",True)):
    with open(OUT+name,"w") as f:
        json.dump(definition(prod),f,indent=2); f.write("\n")
