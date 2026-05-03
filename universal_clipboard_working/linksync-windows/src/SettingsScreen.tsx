import { useState, useEffect } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { enable, isEnabled, disable } from "@tauri-apps/plugin-autostart";
import { motion, AnimatePresence } from "framer-motion";
import { ArrowLeft, Monitor, Settings as SettingsIcon, Power, Smartphone, Trash2, Activity, ChevronDown, Copy, CheckCircle2 } from "lucide-react";

interface DeviceInfo {
    id: string;
    name: string;
}

export default function SettingsScreen({ onBack }: { onBack: () => void }) {
    const [info, setInfo] = useState<DeviceInfo | null>(null);
    const [autoStartEnabled, setAutoStartEnabled] = useState(false);
    const [devices, setDevices] = useState<any[]>([]);
    const [history, setHistory] = useState<any[]>([]);
    const [isHistoryExpanded, setIsHistoryExpanded] = useState(false);
    const [copiedId, setCopiedId] = useState<string | null>(null);
    const [isAppInfoExpanded, setIsAppInfoExpanded] = useState(false);

    const maskId = (id: string) => {
        if (!id || id.length < 8) return id;
        return `${id.substring(0, 3)}**********${id.substring(id.length - 3)}`;
    };

    const fetchDevices = async () => {
        const list: any[] = await invoke("get_trusted_devices");
        setDevices(list);
    };

    const fetchHistory = async () => {
        try {
            const data: any[] = await invoke("get_clipboard_history", { limit: 20 });
            setHistory(data);
        } catch (e) { console.error(e); }
    };

    useEffect(() => {
        invoke("get_my_device_info").then((data: any) => setInfo(data));
        isEnabled().then(setAutoStartEnabled);
        fetchDevices();
        fetchHistory();

        const unlisten = listen("clipboard://update", () => fetchHistory());
        return () => { unlisten.then(u => u()); };
    }, []);

    const toggleAutoStart = async () => {
        if (autoStartEnabled) { await disable(); setAutoStartEnabled(false); }
        else { await enable(); setAutoStartEnabled(true); }
    };

    const removeDevice = async (id: string) => {
        if (window.confirm("Disconnect this device? You will need to re-pair it later.")) {
            await invoke("remove_trusted_device", { id });
            fetchDevices();
        }
    };

    const copyToClipboard = async (entry: any) => {
        if (entry.mime_type === 'image/png') {
            await invoke("reinject_clipboard_entry", { content: entry.content, hash: entry.hash, mime: entry.mime_type });
        } else {
            navigator.clipboard.writeText(entry.content);
        }
        setCopiedId(entry.id);
        setTimeout(() => setCopiedId(null), 2000);
    };

    return (
        <div className="h-screen bg-slate-950 text-white p-8 font-sans animate-in fade-in slide-in-from-right-4 duration-500 overflow-y-auto overflow-x-hidden custom-scrollbar">
            <div className="max-w-4xl mx-auto space-y-10 pb-32">
                <header className="flex items-center justify-between">
                    <div className="flex items-center gap-4">
                        <button onClick={onBack} className="p-3 bg-slate-900 border border-white/5 hover:bg-slate-800 rounded-2xl transition-all text-slate-300 hover:text-white group">
                            <ArrowLeft className="w-6 h-6 group-hover:-translate-x-1 transition-transform" />
                        </button>
                        <h1 className="text-3xl font-black tracking-tighter flex items-center gap-3">
                            Settings
                        </h1>
                    </div>
                </header>

                <div className="grid grid-cols-1 md:grid-cols-2 gap-8">
                    {/* PC Identity Section */}
                    <section className="bg-slate-900 border border-white/5 rounded-[2.5rem] p-8 space-y-6">
                        <h2 className="text-xl font-bold flex items-center gap-2">
                            <Monitor className="w-5 h-5 text-blue-400" />
                            This PC Identity
                        </h2>
                        <div className="space-y-4">
                            <div className="bg-slate-950/50 p-5 rounded-3xl border border-white/5 space-y-1">
                                <label className="text-[10px] text-slate-600 uppercase tracking-widest font-black">Device Name</label>
                                <p className="text-lg font-bold text-slate-200">{info?.name || "..."}</p>
                            </div>
                            <div className="bg-slate-950/50 p-5 rounded-3xl border border-white/5 space-y-1">
                                <label className="text-[10px] text-slate-600 uppercase tracking-widest font-black">Device ID</label>
                                <p className="text-xs font-mono text-slate-400 break-all">{info?.id ? maskId(info.id) : "..."}</p>
                            </div>
                        </div>
                    </section>

                    {/* Behavior Section */}
                    <section className="bg-slate-900 border border-white/5 rounded-[2.5rem] p-8 space-y-6">
                        <h2 className="text-xl font-bold flex items-center gap-2">
                            <Power className="w-5 h-5 text-green-400" />
                            Behavior
                        </h2>
                        <div className="bg-slate-950/50 p-6 rounded-3xl border border-white/5 flex items-center justify-between">
                            <div className="space-y-1">
                                <h3 className="font-bold">Auto-Launch</h3>
                                <p className="text-xs text-slate-500">Run automatically on boot</p>
                            </div>
                            <button onClick={toggleAutoStart} className={`relative inline-flex h-6 w-11 items-center rounded-full transition-colors ${autoStartEnabled ? 'bg-blue-600' : 'bg-slate-800'}`}>
                                <span className={`inline-block h-4 w-4 transform rounded-full bg-white transition-transform ${autoStartEnabled ? 'translate-x-6' : 'translate-x-1'}`} />
                            </button>
                        </div>
                        <div className="p-4 bg-purple-500/5 rounded-2xl border border-purple-500/10 text-xs text-slate-400 leading-relaxed italic">
                            Encryption: X25519 DH Handshake active (AES-256-GCM)
                        </div>
                    </section>
                </div>

                {/* Trusted Devices Management */}
                <section className="bg-slate-900 border border-white/5 rounded-[2.5rem] p-8 space-y-6">
                    <h2 className="text-xl font-bold flex items-center gap-2">
                        <Smartphone className="w-5 h-5 text-blue-400" />
                        Trusted Devices Management
                    </h2>
                    <div className="grid grid-cols-1 gap-3">
                        {devices.map(device => (
                            <div key={device.device_id} className="p-4 bg-slate-950/50 rounded-2xl border border-white/5 flex justify-between items-center group hover:bg-slate-950 transition-colors">
                                <div className="flex items-center gap-3">
                                    <div className="p-2 bg-slate-800 rounded-xl"><Smartphone className="w-4 h-4 text-slate-500" /></div>
                                    <div>
                                        <p className="font-bold text-sm text-slate-200">{device.device_name || "Unknown Smartphone"}</p>
                                        <p className="text-[10px] font-mono text-slate-600">{maskId(device.device_id)}</p>
                                    </div>
                                </div>
                                <button onClick={() => removeDevice(device.device_id)} className="p-2 bg-red-500/10 text-red-500 rounded-xl opacity-0 group-hover:opacity-100 transition-all hover:bg-red-500 hover:text-white">
                                    <Trash2 className="w-4 h-4" />
                                </button>
                            </div>
                        ))}
                    </div>
                </section>

                {/* Sync Activity Accordion */}
                <section className="bg-slate-900 border border-white/5 rounded-[2.5rem]">
                    <button 
                        onClick={() => {
                            setIsHistoryExpanded(!isHistoryExpanded);
                            if (!isHistoryExpanded) fetchHistory();
                        }}
                        className="w-full p-8 flex items-center justify-between hover:bg-white/5 transition-colors"
                    >
                        <div className="flex items-center gap-3">
                            <Activity className="w-6 h-6 text-purple-400" />
                            <h2 className="text-xl font-bold">Sync Activity (Recent)</h2>
                        </div>
                        <motion.div animate={{ rotate: isHistoryExpanded ? 180 : 0 }}>
                            <ChevronDown className="w-6 h-6 text-slate-500" />
                        </motion.div>
                    </button>
                    
                    <AnimatePresence>
                        {isHistoryExpanded && (
                            <motion.div 
                                initial={{ height: 0 }}
                                animate={{ height: 'auto' }}
                                exit={{ height: 0 }}
                                className="border-t border-white/5 bg-slate-950/30 overflow-hidden"
                            >
                                <div className="p-6 max-h-[500px] overflow-y-auto custom-scrollbar space-y-4">
                                    {history.length === 0 && (
                                        <p className="text-slate-500 text-center py-10 italic">No recent sync activity found.</p>
                                    )}
                                    {history.map(entry => {
                                        const isSent = entry.source_device === 'self';
                                        return (
                                            <div key={entry.id} className="p-5 bg-slate-900 border border-white/5 rounded-3xl space-y-3 group hover:border-purple-500/20 transition-all">
                                                <div className="flex justify-between items-center">
                                                    <div className="flex items-center gap-2">
                                                        <span className={`text-[9px] font-black uppercase tracking-widest px-2 py-0.5 rounded-full ${isSent ? 'bg-blue-500/10 text-blue-500 border border-blue-500/20' : 'bg-green-500/10 text-green-500 border border-green-500/20'}`}>
                                                            {isSent ? 'Sent to Phone' : 'Received'}
                                                        </span>
                                                        <span className="text-[10px] text-slate-500 font-mono">
                                                            {new Date(entry.timestamp).toLocaleTimeString()}
                                                        </span>
                                                    </div>
                                                    <button onClick={() => copyToClipboard(entry)} className="p-2 bg-slate-950 rounded-xl text-slate-500 hover:text-white transition-colors">
                                                        {copiedId === entry.id ? <CheckCircle2 className="w-4 h-4 text-green-500" /> : <Copy className="w-4 h-4" />}
                                                    </button>
                                                </div>
                                                <div className="p-3 bg-slate-950 rounded-2xl border border-white/5">
                                                    {entry.mime_type === 'image/png' ? (
                                                        <img
                                                            src={`data:image/png;base64,${entry.content}`}
                                                            alt="Synced screenshot"
                                                            className="max-h-40 w-auto rounded-xl object-contain"
                                                        />
                                                    ) : (
                                                        <p className="text-xs font-mono text-slate-300 break-all line-clamp-2 italic">{entry.content}</p>
                                                    )}
                                                </div>
                                            </div>
                                        );
                                    })}
                                </div>
                            </motion.div>
                        )}
                    </AnimatePresence>
                </section>

                {/* App Info & Performance Section */}
                <section className="bg-slate-900 border border-white/5 rounded-[2.5rem]">
                    <button 
                        onClick={() => setIsAppInfoExpanded(!isAppInfoExpanded)}
                        className="w-full p-8 flex items-center justify-between hover:bg-white/5 transition-colors"
                    >
                        <div className="flex items-center gap-3">
                            <SettingsIcon className="w-6 h-6 text-amber-400" />
                            <h2 className="text-xl font-bold">App Info & Performance</h2>
                        </div>
                        <motion.div animate={{ rotate: isAppInfoExpanded ? 180 : 0 }}>
                            <ChevronDown className="w-6 h-6 text-slate-500" />
                        </motion.div>
                    </button>
                    
                    <AnimatePresence>
                        {isAppInfoExpanded && (
                            <motion.div 
                                initial={{ height: 0 }}
                                animate={{ height: 'auto' }}
                                exit={{ height: 0 }}
                                className="border-t border-white/5 bg-slate-950/30 overflow-hidden"
                            >
                                <div className="p-8 space-y-8">
                                    <p className="text-sm text-slate-400 leading-relaxed max-w-2xl">
                                        LinkSync is basically Apple's Universal Clipboard, but custom-built for Windows and Android. 
                                        You can copy text, links, or photos on your phone, and instantly hit Ctrl+V on your PC to paste it. 
                                        What makes it special is that it doesn't need the internet or the cloud—it beams the data 
                                        peer-to-peer using Wi-Fi, and if there's no Wi-Fi, it seamlessly falls back to Bluetooth. 
                                        Plus, everything is secured with military-grade, end-to-end encryption, so nobody can 
                                        intercept your clipboard data.
                                    </p>

                                    <div className="space-y-6">
                                        <h3 className="text-xs font-black uppercase tracking-widest text-amber-400">Transfer Latency (Estimated)</h3>
                                        
                                        <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
                                            {/* Wi-Fi Stats */}
                                            <div className="bg-slate-900/50 border border-white/5 rounded-3xl p-6 space-y-4">
                                                <h4 className="text-sm font-bold text-slate-200 underline decoration-blue-500/50 underline-offset-4">Wi-Fi (mDNS/TCP)</h4>
                                                <div className="space-y-3">
                                                    <div className="flex justify-between items-center text-xs">
                                                        <span className="text-slate-500">Clipboard (Text)</span>
                                                        <span className="font-mono font-bold text-blue-400">~40 ms</span>
                                                    </div>
                                                    <div className="border-t border-white/5 pt-3 flex justify-between items-center text-xs">
                                                        <span className="text-slate-500">Screenshot (~2MB)</span>
                                                        <span className="font-mono font-bold text-blue-400">~350 ms</span>
                                                    </div>
                                                </div>
                                            </div>

                                            {/* Bluetooth Stats */}
                                            <div className="bg-slate-900/50 border border-white/5 rounded-3xl p-6 space-y-4">
                                                <h4 className="text-sm font-bold text-slate-200 underline decoration-amber-500/50 underline-offset-4">Bluetooth (RFCOMM)</h4>
                                                <div className="space-y-3">
                                                    <div className="flex justify-between items-center text-xs">
                                                        <span className="text-slate-500">Clipboard (Text)</span>
                                                        <span className="font-mono font-bold text-amber-500">~180 ms</span>
                                                    </div>
                                                    <div className="border-t border-white/5 pt-3 flex justify-between items-center text-xs">
                                                        <span className="text-slate-500">Screenshot (~2MB)</span>
                                                        <span className="font-mono font-bold text-amber-500">~7,200 ms</span>
                                                    </div>
                                                </div>
                                            </div>
                                        </div>
                                    </div>

                                    <div className="pt-8 border-t border-white/5 flex items-center justify-between">
                                        <p className="text-[10px] text-slate-500 font-black uppercase tracking-widest">
                                            Developed by: <a href="https://www.linkedin.com/in/keshorevm/" target="_blank" rel="noopener noreferrer" className="text-blue-400 hover:text-blue-300 transition-colors underline decoration-blue-500/30 underline-offset-4">Keshore Venkatachalam Murugesan</a>
                                        </p>
                                        <span className="text-[10px] text-slate-700 font-mono">v1.0.0-stable</span>
                                    </div>
                                </div>
                            </motion.div>
                        )}
                    </AnimatePresence>
                </section>
            </div>
        </div>
    );
}
