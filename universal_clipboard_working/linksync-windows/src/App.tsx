import { useState, useEffect } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import SetupScreen from "./SetupScreen";
import SettingsScreen from "./SettingsScreen";
import { motion, AnimatePresence } from "framer-motion";
import { Smartphone, Activity, HardDrive, Settings, Shield } from "lucide-react";
import "./App.css";

const LineBar = ({ label, percentage, color }: { label: string, percentage: number, color: string }) => (
  <div className="space-y-1.5 w-full">
    <div className="flex justify-between text-[10px] font-bold uppercase tracking-widest text-slate-500">
      <span>{label}</span>
      <span>{percentage}%</span>
    </div>
    <div className="h-2 w-full bg-slate-800 rounded-full overflow-hidden border border-white/5">
      <motion.div 
        initial={{ width: 0 }}
        animate={{ width: `${percentage}%` }}
        className={`h-full ${color} rounded-full`}
      />
    </div>
  </div>
);

const Dashboard = ({ onOpenSettings, onPairNew }: { onOpenSettings: () => void, onPairNew: () => void }) => {
  const [devices, setDevices] = useState<any[]>([]);
  const [sessionStatus, setSessionStatus] = useState({ 
    active_connections: 0, 
    secure_sessions: 0,
    connected_device_ids: [] as string[],
    device_mediums: {} as Record<string, string>
  });
  const [expandedCard, setExpandedCard] = useState<'trust' | 'session' | 'storage' | null>(null);

  const fetchDevices = async () => {
    const list: any[] = await invoke("get_trusted_devices");
    setDevices(list);
  };

  const fetchSessionStatus = async () => {
    try {
      const status: any = await invoke("get_session_status");
      setSessionStatus(status);
    } catch (e) {
      console.error("Failed to fetch session status:", e);
    }
  };

  useEffect(() => {
    fetchDevices();
    fetchSessionStatus();
    
    const unlisten = listen("session-status-changed", (event: any) => {
      setSessionStatus(event.payload);
    });

    const interval = setInterval(fetchSessionStatus, 3000);
    return () => {
      clearInterval(interval);
      unlisten.then(u => u());
    };
  }, []);

  const toggleExpand = (card: 'trust' | 'session' | 'storage') => {
    setExpandedCard(expandedCard === card ? null : card);
  };

  const activeMedium = Object.values(sessionStatus.device_mediums)[0] || "Link";

  return (
    <div className="space-y-12 animate-in fade-in slide-in-from-bottom-4 duration-700">
      <header className="flex justify-between items-end mb-4">
        <div className="space-y-1">
          <h1 className="text-5xl font-black tracking-tighter text-white">
            Dashboard
          </h1>
          <p className="text-slate-500 font-medium tracking-wide items-center flex gap-2">
            Home <span className="w-1 h-1 rounded-full bg-slate-700"></span> 
            {sessionStatus.active_connections > 0 ? 'Device Connected' : 'Waiting for Connection'}
          </p>
        </div>
        <div className="flex items-center gap-3">
          <button
            onClick={onPairNew}
            className="px-6 py-3 bg-blue-600 hover:bg-blue-500 text-white transition-all rounded-2xl font-bold flex items-center gap-2 shadow-lg shadow-blue-500/10 active:scale-95 border border-blue-400/20"
          >
            <Smartphone className="w-5 h-5" />
            Pair Device
          </button>
          <button
            onClick={onOpenSettings}
            className="p-3 bg-slate-800 border border-white/5 hover:bg-slate-700 rounded-2xl transition-all text-slate-300 hover:text-white"
            title="Settings"
          >
            <Settings className="w-6 h-6" />
          </button>
        </div>
      </header>

      <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
        {/* 🛡️ Trust Manager Card */}
        <div 
          onClick={() => toggleExpand('trust')}
          className={`p-6 rounded-[2.5rem] bg-slate-900 border border-white/5 cursor-pointer transition-all duration-300 ${expandedCard === 'trust' ? 'ring-2 ring-blue-500/50 bg-slate-800/80 shadow-2xl' : 'hover:bg-slate-800/50'}`}
        >
          <div className="flex items-start justify-between mb-2">
            <div className="p-3 bg-blue-600/10 rounded-2xl">
              <Shield className="w-6 h-6 text-blue-400" />
            </div>

          </div>
          <div>
            <h3 className="font-bold text-lg">Trust Manager</h3>
            <p className="text-sm text-slate-400 font-medium">{devices.length} Devices Bonded</p>
          </div>
          <AnimatePresence>
            {expandedCard === 'trust' && (
              <motion.div 
                initial={{ height: 0, opacity: 0 }}
                animate={{ height: 'auto', opacity: 1 }}
                exit={{ height: 0, opacity: 0 }}
                className="mt-6 pt-6 border-t border-white/5 space-y-3 overflow-hidden"
                onClick={(e) => e.stopPropagation()}
              >
                {devices.map(d => (
                  <div key={d.device_id} className="flex items-center gap-3 p-3 bg-slate-950/50 rounded-xl border border-white/5">
                    <Smartphone className="w-4 h-4 text-slate-500" />
                    <span className="text-sm font-medium text-slate-300">{d.device_name || "Unknown"}</span>
                  </div>
                ))}
              </motion.div>
            )}
          </AnimatePresence>
        </div>

        {/* 📈 Session Status Card */}
        <div 
          onClick={() => toggleExpand('session')}
          className={`p-6 rounded-[2.5rem] bg-slate-900 border border-white/5 cursor-pointer transition-all duration-300 ${expandedCard === 'session' ? 'ring-2 ring-green-500/50 bg-slate-800/80 shadow-2xl' : 'hover:bg-slate-800/50'}`}
        >
          <div className="flex items-start justify-between mb-2">
            <div className={`p-3 rounded-2xl ${sessionStatus.active_connections > 0 ? 'bg-green-600/10' : 'bg-slate-800'}`}>
              <Activity className={`w-6 h-6 ${sessionStatus.active_connections > 0 ? 'text-green-400' : 'text-slate-500'}`} />
            </div>

          </div>
          <div>
             <h3 className="font-bold text-lg">Session Status</h3>
             <div className="text-sm text-slate-400 font-medium flex items-center gap-1.5">
               <span>{sessionStatus.secure_sessions > 0 ? 'Encrypted' : 'Standard'}</span>
               <span className="text-slate-600">•</span>
               {sessionStatus.active_connections > 0 ? (
                 <span className="text-green-400 animate-pulse drop-shadow-[0_0_8px_rgba(74,222,128,0.8)] font-semibold tracking-wide">
                   Active via {activeMedium}
                 </span>
               ) : (
                 <span>Idle</span>
               )}
             </div>
          </div>
          <AnimatePresence>
            {expandedCard === 'session' && (
              <motion.div 
                initial={{ height: 0, opacity: 0 }}
                animate={{ height: 'auto', opacity: 1 }}
                exit={{ height: 0, opacity: 0 }}
                className="mt-6 pt-6 border-t border-white/5 space-y-2 overflow-hidden"
                onClick={(e) => e.stopPropagation()}
              >
                <div className="p-3 bg-slate-950/50 rounded-xl border border-white/5 flex flex-col gap-1">
                  <span className="text-[10px] uppercase font-black text-slate-600 tracking-widest">Connection Mediums</span>
                  <div className="flex flex-wrap gap-2 mt-2">
                    {['Wi-Fi', 'Bluetooth'].map(m => (
                      <span key={m} className={`px-2.5 py-1 rounded-lg text-[10px] font-bold border ${activeMedium === m ? 'bg-green-500/10 border-green-500/30 text-green-400' : 'bg-slate-800/50 border-white/5 text-slate-600'}`}>
                        {m}
                      </span>
                    ))}
                  </div>
                </div>
              </motion.div>
            )}
          </AnimatePresence>
        </div>

        {/* 💾 Sync Storage Card */}
        <div 
          onClick={() => toggleExpand('storage')}
          className={`p-6 rounded-[2.5rem] bg-slate-900 border border-white/5 cursor-pointer transition-all duration-300 ${expandedCard === 'storage' ? 'ring-2 ring-purple-500/50 bg-slate-800/80 shadow-2xl' : 'hover:bg-slate-800/50'}`}
        >
          <div className="flex items-start justify-between mb-2">
            <div className="p-3 bg-purple-600/10 rounded-2xl">
              <HardDrive className="w-6 h-6 text-purple-400" />
            </div>

          </div>
          <div>
            <h3 className="font-bold text-lg">Sync Storage</h3>
            <p className="text-sm text-slate-400 font-medium">2.4 GB used</p>
          </div>
          <AnimatePresence>
            {expandedCard === 'storage' && (
              <motion.div 
                initial={{ height: 0, opacity: 0 }}
                animate={{ height: 'auto', opacity: 1 }}
                exit={{ height: 0, opacity: 0 }}
                className="mt-6 pt-6 border-t border-white/5 space-y-5 overflow-hidden"
                onClick={(e) => e.stopPropagation()}
              >
                <LineBar label="Used Storage" percentage={12} color="bg-purple-500" />
                <LineBar label="Available" percentage={88} color="bg-slate-700" />
              </motion.div>
            )}
          </AnimatePresence>
        </div>
      </div>
    </div>
  );
};

// ClipboardHistory component removed from main view (to be integrated into Settings)


function App() {
  const [route, setRoute] = useState<"loading" | "setup" | "dashboard" | "settings">("loading");

  useEffect(() => {
    const checkSetup = async () => {
      try {
        const devices: any[] = await invoke("get_trusted_devices");
        setRoute(devices.length > 0 ? "dashboard" : "setup");
      } catch (e) {
        console.error("Setup check failed:", e);
        setRoute("setup");
      }
    };
    checkSetup();
  }, []);

  if (route === "loading") return (
    <div className="min-h-screen bg-slate-950 flex items-center justify-center">
      <div className="w-12 h-12 border-4 border-blue-500 border-t-transparent rounded-full animate-spin" />
    </div>
  );

  return (
    <AnimatePresence mode="wait">
      {route === "setup" && (
        <motion.div
          key="setup"
          initial={{ opacity: 0 }}
          animate={{ opacity: 1 }}
          exit={{ opacity: 0, x: -100 }}
          transition={{ duration: 0.5 }}
        >
          <SetupScreen onComplete={() => setRoute("dashboard")} />
        </motion.div>
      )}
      
      {route === "dashboard" && (
        <motion.div
          key="dashboard"
          initial={{ opacity: 0, x: 100 }}
          animate={{ opacity: 1, x: 0 }}
          exit={{ opacity: 0, x: -100 }}
          transition={{ duration: 0.5 }}
          className="h-screen bg-slate-950 text-white p-8 overflow-y-auto custom-scrollbar"
        >
          <div className="max-w-6xl mx-auto">
            <Dashboard 
              onOpenSettings={() => setRoute("settings")} 
              onPairNew={() => setRoute("setup")}
            />
          </div>
        </motion.div>
      )}

      {route === "settings" && (
        <motion.div
          key="settings"
          initial={{ opacity: 0, x: 100 }}
          animate={{ opacity: 1, x: 0 }}
          exit={{ opacity: 0, x: -100 }}
          transition={{ duration: 0.5 }}
        >
          <SettingsScreen onBack={() => setRoute("dashboard")} />
        </motion.div>
      )}
    </AnimatePresence>
  );
}

export default App;
