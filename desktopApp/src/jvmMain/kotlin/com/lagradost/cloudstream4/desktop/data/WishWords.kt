package com.lagradost.cloudstream4.desktop.data

/** The words [WishParser] knows, in English, French and Chinese. Without accents and capitals, those are taken off before looking */
internal object WishWords {
    sealed interface Meaning
    /** Adds [wish], or keeps out what [without] says when it is negated. Null when there is no opposite */
    data class Means(val wish: (thisYear: Int) -> Wish, val without: ((thisYear: Int) -> Wish)?) : Meaning
    /** Known, and nothing to look for */
    data object Filler : Meaning
    data object Not : Meaning
    /** Also holds for what follows an "and" */
    data object Without : Meaning
    data object Or : Meaning
    data object And : Meaning
    data object But : Meaning
    /** A name follows */
    data object Like : Meaning

    private val all = HashMap<List<String>, Meaning>()
    /** Words from their first part to all that start with it, the longest first */
    val byStart: Map<String, List<Pair<List<String>, Meaning>>>

    private fun add(meaning: Meaning, vararg words: String) = words.flatMap { it.split(";") }.map { it.trim() }.filter { it.isNotEmpty() }
        .forEach { all[WishParser.tokens(it).map(WishParser.Token::plain)] = meaning }

    private fun of(wish: Wish, without: Wish? = null) = Means({ wish }, without?.let { { _ -> it } })
    private fun mood(mood: Mood) = of(Wish(moods = setOf(mood)), if (mood.against != null) Wish(withoutMoods = setOf(mood)) else null)
    private fun genre(vararg ids: Int) = of(Wish(genres = ids.toSet()), Wish(withoutGenres = ids.toSet()))
    private fun topic(topic: Topic) = of(Wish(topics = setOf(topic)), Wish(withoutTopics = setOf(topic)))
    private fun language(vararg codes: String) = of(Wish(languages = codes.toSet()), Wish(withoutLanguages = codes.toSet()))
    private fun country(code: String) = of(Wish(country = code))

    /** Movies from before this are old for most people */
    private const val OLD = 1980

    init {
        // What asks, and says nothing about the title
        add(
            Filler,
            "a;an;the;some;any;something;anything;thing;one;ones;please;i;me;my;we;us;you;that;which;who;is;are;it;its;be;this;of;to;for;in;on;at;by;s;t;d;m;ll;re;ve",
            "i want;i d like;i would like;we d like;we would like;i like;i feel like;feel like;i m in the mood for;in the mood for;mood;want;would;like to;to watch;watch;watching;see;find;find me;give me;show me;show us;recommend;suggest;let s;can;could;have;has;need;looking for;look for;search",
            "tonight;today;this evening;evening;night;weekend;now;about;with;from;set in;made in;good;great;nice;best;really;very;quite;pretty;rather;too;so;bit;a bit;a little;little;lot;kind;kind of;sort of;type;style;genre;where;when;there;maybe;perhaps;just;only;more;theme;themed;story;stories;episode;episodes;season;seasons;ideally;preferably;language;speaking;era;time;times",
            "un;une;des;du;de;d;le;la;les;l;j;je;on;nous;moi;m;me;qui;que;qu;c;ce;cet;cette;est;soit;y;en;a;au;aux;dans;sur;avec;pour;par;se;s;quelque chose;quelquechose;chose;truc;un truc",
            "je veux;je voudrais;j aimerais;j ai envie;ai envie;envie;on veut;on voudrait;veux;voudrais;aimerais;voir;regarder;regarde;trouve;trouve moi;donne moi;montre moi;propose;propose moi;cherche;je cherche;comme film;comme serie;svp;s il te plait;s il vous plait;stp",
            "ce soir;soir;soiree;aujourd hui;week end;bon;bonne;bons;bonnes;bien;beau;belle;super;vraiment;tres;assez;plutot;trop;peu;un peu;petit;petite;genre;style;type;histoire;histoires;ou il y a;il y a;peut etre;juste;seulement;plus;theme;epoque;langue;parle;tourne;saison;saisons;fait;font;fasse;faire",
            "我;我们;想;想要;要;看;想看;要看;来;来个;来部;来点;找;帮;帮我;给;给我;请;推荐;介绍;一;一个;一部;一些;一点;个;部;点;些;有;有点;有没有;能;可以;吗;呢;吧;啊;的;地;得;了;在;是;那种;这种;种;类;类型;类的;型;风格;题材;关于;讲;今晚;今天;晚上;现在;周末;很;非常;比较;特别;太;更;最;好;好看;好看的;精彩;左右;故事;适合;能够;什么;感觉;心情;发行;上映;拍;拍的;出品;集;每集",
        )
        add(Not, "not;no;isn t;aren t;don t want;do not want;nothing;never;non;pas;pas de;pas du;pas d;pas trop;aucun;aucune;rien de;jamais;ne;n;nor;ni;不;不要;不想;不想看;不是;不太;不那么;别;别太;不算")
        add(Without, "without;except;anything but;sans;sauf;excepte;hors;没有;没;无;不含;不带;除了")
        add(Or, "or;ou;ou bien;或;或者;还是;、;/")
        add(And, "and;et;ainsi que;also;aussi;&;+;和;与;跟;以及;又;而且;并且;也;还")
        add(But, "but;yet;though;mais;pourtant;但;但是;不过;可是")
        add(
            Like,
            "like;something like;similar to;similar;same as;same style as;in the style of;in the vein of;in the spirit of;reminiscent of;much like;close to",
            "comme;quelque chose comme;un truc comme;du genre de;dans le genre de;du style de;dans le style de;dans l esprit de;semblable a;proche de;qui ressemble a;ressemblant a;similaire a",
            "像;好像;类似;类似于;和;跟",
        )
        // "and" in Chinese only starts a name when 一样 follows, the parser looks for that
        add(And, "和;跟")

        // Moods
        add(mood(Mood.Funny), "funny;fun;hilarious;humorous;humor;humour;laugh;to laugh;laughs;make me laugh;makes me laugh;that makes me laugh;witty;silly;drole;droles;marrant;marrante;marrants;rigolo;rigolote;amusant;amusante;hilarant;hilarante;pour rire;qui fait rire;qui me fait rire;rire;rigoler;pour rigoler;humour;搞笑;好笑;幽默;滑稽;爆笑;开心一笑;笑;好玩;逗")
        add(mood(Mood.FeelGood), "feel good;feelgood;uplifting;heartwarming;heart warming;happy;cheerful;joyful;positive;optimistic;wholesome;cheer me up;to cheer me up;happy ending;qui fait du bien;fait du bien;reconfortant;reconfortante;joyeux;joyeuse;positif;positive;optimiste;qui remonte le moral;remonter le moral;bonne humeur;de bonne humeur;chaleureux;chaleureuse;温馨;温暖;暖心;治愈;治愈系;快乐;开心;正能量;励志")
        add(mood(Mood.Tense), "tense;suspenseful;suspense;gripping;thrilling;edge of my seat;edge of the seat;nail biting;intense;haletant;haletante;a suspense;du suspense;tendu;tendue;palpitant;palpitante;prenant;prenante;stressant;stressante;紧张;刺激;紧张刺激;悬念;扣人心弦")
        add(mood(Mood.Scary), "scary;frightening;terrifying;creepy;spooky;that scares me;scare me;scares;jump scares;scared;effrayant;effrayante;effrayants;flippant;flippante;terrifiant;terrifiante;qui fait peur;fait peur;faire peur;peur;angoissant;angoissante;吓人;可怕;恐怖的;惊悚恐怖;害怕")
        add(mood(Mood.Sad), "sad;sadness;depressing;tragic;tearjerker;tear jerker;to cry;cry;makes me cry;that makes me cry;crying;heartbreaking;moving;touching;emotional;triste;tristes;tragique;deprimant;deprimante;pour pleurer;qui fait pleurer;pleurer;bouleversant;bouleversante;emouvant;emouvante;touchant;touchante;悲伤;伤感;催泪;感人;想哭;哭;难过;虐心;悲剧;沉重;压抑")
        add(mood(Mood.MindBending), "mind bending;mindbending;mind blowing;mindblowing;mindfuck;mind fuck;twisted;twist;plot twist;with a twist;twists;clever;smart;complex;confusing;makes me think;that makes me think;trippy;surreal;weird;strange;qui retourne le cerveau;retourne le cerveau;prise de tete;retournement de situation;twist final;complexe;intelligent;intelligente;tordu;tordue;surrealiste;bizarre;etrange;qui fait reflechir;烧脑;反转;神反转;脑洞;脑洞大开;复杂;奇怪;超现实;高智商")
        add(mood(Mood.Romantic), "romantic;love;love story;love stories;date night;for a date;romantique;romantiques;amour;d amour;histoire d amour;film d amour;pour un rendez vous;浪漫;爱;甜蜜;甜;约会")
        add(mood(Mood.Relaxing), "relaxing;relaxed;calm;quiet;cozy;cosy;gentle;chill;easy;easy going;light;lighthearted;light hearted;soothing;slow;to relax;relax;to unwind;unwind;relaxant;relaxante;calme;tranquille;doux;douce;leger;legere;detente;pour se detendre;se detendre;reposant;reposante;apaisant;apaisante;cocooning;轻松;放松;平静;安静;舒服;舒缓;休闲;解压;下饭;慢节奏")
        add(mood(Mood.Epic), "epic;epics;grand;spectacular;grandiose;sweeping;larger than life;epique;epiques;spectaculaire;epopee;fresque;grand spectacle;a grand spectacle;史诗;史诗级;宏大;大场面;气势磅礴;壮观")
        add(mood(Mood.Family), "family;for the family;for the whole family;with the family;family friendly;kids;for kids;for the kids;with kids;with the kids;with my kids;for my kids;children;for children;child friendly;famille;en famille;pour la famille;pour toute la famille;familial;familiale;familiaux;enfants;enfant;pour enfants;pour les enfants;avec les enfants;avec mes enfants;家庭;全家;合家欢;全家人;孩子;小孩;儿童;亲子;和孩子;跟孩子;给孩子")
        add(of(Wish(moods = setOf(Mood.Sad)), Wish(moods = setOf(Mood.FeelGood))), "sad ending;triste fin;悲剧结局")

        // Genres
        add(genre(35), "comedy;comedies;sitcom;sitcoms;comedie;comedies;comique;喜剧;喜剧片;轻喜剧")
        add(genre(53), "thriller;thrillers;thriller psychologique;psychological thriller;惊悚;惊悚片;悬疑惊悚")
        add(genre(27), "horror;horrors;horror film;horror movie;horreur;d horreur;film d horreur;films d horreur;epouvante;d epouvante;恐怖;恐怖片;鬼片;惊吓")
        add(genre(28), "action;action packed;action film;film d action;d action;动作;动作片;打斗;枪战")
        add(genre(12), "adventure;adventures;aventure;aventures;d aventure;d aventures;冒险;冒险片;历险")
        add(genre(16), "animation;animated;cartoon;cartoons;anime film;anime movie;pixar;disney;dessin anime;dessins animes;d animation;动画;动画片;卡通")
        add(genre(80), "crime;crimes;crime story;gangster;gangsters;policier;policiere;policiers;polar;polars;犯罪;犯罪片;警匪;黑帮")
        add(genre(99), "documentary;documentaries;docu;documentaire;documentaires;纪录片;纪录;记录片")
        add(genre(18), "drama;dramas;dramatic;drame;drames;dramatique;剧情;剧情片;文艺;文艺片")
        add(genre(14), "fantasy;fantastique;heroic fantasy;fantaisie;奇幻;魔幻;玄幻;奇幻片")
        add(genre(36), "historical;history;period piece;period drama;costume drama;historique;historiques;film d epoque;en costume;en costumes;历史;历史片;古装;古装片")
        add(genre(10402), "musical;musicals;music;about music;comedie musicale;comedies musicales;musique;歌舞;歌舞片;音乐;音乐片")
        add(genre(9648), "mystery;mysteries;mysterious;mystere;mysteres;mysterieux;enigme;悬疑;悬疑片;推理;解谜")
        add(genre(10749), "romance;romances;romantic film;爱情;爱情片;恋爱")
        add(genre(878), "science fiction;sci fi;scifi;sf;s f;film de science fiction;d anticipation;anticipation;科幻;科幻片")
        add(genre(10752), "war;war film;war movie;military;guerre;de guerre;film de guerre;militaire;战争;战争片;军事")
        add(genre(37), "western;westerns;cowboy;cowboys;西部;西部片;牛仔")
        add(genre(35, 10749), "romcom;rom com;romcoms;rom coms;romantic comedy;romantic comedies;comedie romantique;comedies romantiques;爱情喜剧;浪漫喜剧")
        add(genre(35, 18), "dramedy;comedy drama;comedie dramatique;comedies dramatiques")

        // What it is about
        add(topic(Topic.Heist), "heist;heists;bank robbery;robbery;braquage;braquages;casse;cambriolage;hold up;抢劫;盗窃;劫案;偷盗")
        add(topic(Topic.TimeTravel), "time travel;time travels;time loop;time machine;voyage dans le temps;voyages dans le temps;boucle temporelle;时间旅行;穿越;穿越时空;时间循环;时光机")
        add(topic(Topic.Zombies), "zombie;zombies;morts vivants;丧尸;僵尸")
        add(topic(Topic.Vampires), "vampire;vampires;吸血鬼")
        add(topic(Topic.Witches), "witch;witches;sorciere;sorcieres;女巫")
        add(topic(Topic.Monsters), "monster;monsters;monstre;monstres;怪物;怪兽")
        add(topic(Topic.Ghosts), "ghost;ghosts;haunted house;fantome;fantomes;maison hantee;鬼;幽灵;鬼魂;鬼屋")
        add(topic(Topic.Space), "space;outer space;spaceship;spaceships;astronaut;astronauts;espace;dans l espace;l espace;vaisseau spatial;astronaute;astronautes;太空;宇宙;飞船;宇航员;航天")
        add(topic(Topic.Aliens), "alien;aliens;extraterrestrial;extraterrestre;extraterrestres;外星人;外星")
        add(topic(Topic.Robots), "robot;robots;ai;artificial intelligence;android;androids;intelligence artificielle;ia;机器人;人工智能")
        add(topic(Topic.Dinosaurs), "dinosaur;dinosaurs;dinosaure;dinosaures;恐龙")
        add(topic(Topic.Dragons), "dragon;dragons;龙")
        add(topic(Topic.Magic), "magic;magical;wizard;wizards;magie;magique;magiques;sorcier;sorciers;magicien;魔法;巫师")
        add(topic(Topic.FairyTale), "fairy tale;fairy tales;fairytale;conte de fees;contes de fees;童话")
        add(topic(Topic.Superheroes), "superhero;superheroes;super hero;super heroes;superhero movie;super heros;superheros;超级英雄;超英")
        add(topic(Topic.Christmas), "christmas;xmas;noel;de noel;圣诞;圣诞节")
        add(topic(Topic.Halloween), "halloween;万圣节")
        add(topic(Topic.TrueStory), "true story;true stories;based on a true story;real story;real events;true events;histoire vraie;histoires vraies;tire d une histoire vraie;fait reel;faits reels;真实故事;真实事件;真人真事;真实")
        add(topic(Topic.Biography), "biopic;biopics;biography;biographies;biographie;biographique;传记;传记片")
        add(topic(Topic.RoadTrip), "road trip;road trips;road movie;road movies;公路片;公路;旅行")
        add(topic(Topic.SerialKiller), "serial killer;serial killers;tueur en serie;tueurs en serie;连环杀手;连环杀人")
        add(topic(Topic.Detective), "detective;detectives;whodunit;whodunnit;murder mystery;investigation;enquete;enquetes;enqueteur;侦探;破案;探案")
        add(topic(Topic.Police), "police;cop;cops;flic;flics;警察;刑警")
        add(topic(Topic.Mafia), "mafia;mob;mobsters;mafieux;黑手党;黑社会")
        add(topic(Topic.Hitman), "hitman;hitmen;assassin;assassins;tueur a gages;tueurs a gages;杀手;刺客")
        add(topic(Topic.Courtroom), "courtroom;court;trial;lawyer;lawyers;proces;tribunal;avocat;avocats;法庭;律师")
        add(topic(Topic.Prison), "prison;prison break;prison escape;jail;evasion;监狱;越狱")
        add(topic(Topic.Spies), "spy;spies;espionage;secret agent;espion;espions;espionne;espionnage;d espionnage;agent secret;间谍;谍战;特工")
        add(topic(Topic.Revenge), "revenge;vengeance;复仇;报仇")
        add(topic(Topic.MartialArts), "martial arts;kung fu;kungfu;karate;arts martiaux;d arts martiaux;武侠;武侠片;功夫;功夫片;武打;武术")
        add(topic(Topic.Samurai), "samurai;samurais;samourai;samourais;武士")
        add(topic(Topic.Ninjas), "ninja;ninjas;忍者")
        add(topic(Topic.Pirates), "pirate;pirates;海盗")
        add(topic(Topic.Knights), "knight;knights;chevalier;chevaliers;骑士")
        add(topic(Topic.TreasureHunt), "treasure;treasure hunt;chasse au tresor;tresor;寻宝;宝藏;盗墓")
        add(topic(Topic.Survival), "survival;survivors;survie;survivre;生存;求生")
        add(topic(Topic.Disaster), "disaster;disasters;disaster movie;film catastrophe;catastrophe;灾难;灾难片")
        add(topic(Topic.PostApocalypse), "post apocalyptic;postapocalyptic;apocalypse;apocalyptic;end of the world;post apocalyptique;apocalyptique;fin du monde;末日;末世;世界末日")
        add(topic(Topic.Dystopia), "dystopia;dystopian;dystopie;dystopique;反乌托邦")
        add(topic(Topic.Cyberpunk), "cyberpunk;赛博朋克")
        add(topic(Topic.WorldWar2), "world war 2;world war ii;ww2;wwii;second world war;seconde guerre mondiale;deuxieme guerre mondiale;二战;第二次世界大战")
        add(topic(Topic.Sharks), "shark;sharks;requin;requins;鲨鱼")
        add(topic(Topic.Dogs), "dog;dogs;chien;chiens;狗;狗狗")
        add(topic(Topic.Cats), "cat;cats;chat;chats;猫;猫咪")
        add(topic(Topic.Horses), "horse;horses;cheval;chevaux;马")
        add(topic(Topic.Cooking), "cooking;food;chef;chefs;cuisine;cuisinier;gastronomie;美食;做饭;厨师;厨房")
        add(topic(Topic.School), "high school;school;lycee;ecole;college;校园;学校;高中")
        add(topic(Topic.ComingOfAge), "coming of age;growing up;teen;teens;teenage;teenagers;adolescence;adolescent;adolescents;ado;ados;青春;成长;青春片")
        add(topic(Topic.Friendship), "friendship;friends;buddy movie;amitie;amis;entre amis;友情;友谊;朋友")
        add(topic(Topic.Wedding), "wedding;weddings;mariage;mariages;婚礼;结婚")
        add(topic(Topic.Hospital), "hospital;medical;doctor;doctors;hopital;medecin;medecins;医院;医疗;医生")
        add(topic(Topic.Politics), "politics;political;politique;politiques;政治")
        add(topic(Topic.Sport), "sport;sports;football;soccer;boxing;basketball;boxe;foot;体育;运动;足球;篮球;拳击")
        add(topic(Topic.Cars), "car race;car races;racing;cars;course automobile;courses de voitures;voitures;赛车;飙车")
        add(topic(Topic.DarkComedy), "dark comedy;dark comedies;black comedy;dark humor;dark humour;black humor;black humour;humour noir;comedie noire;黑色幽默;黑色喜剧")
        add(topic(Topic.Violence), "violence;violent;violente;violents;gore;gory;blood;bloody;sang;sanglant;sanglante;brutal;暴力;血腥;流血")

        // Movie or show
        add(of(Wish(movie = true), Wish(movie = false)), "movie;movies;film;films;flick;feature film;long metrage;电影;影片;片;片子;大片")
        add(
            of(Wish(movie = false), Wish(movie = true)),
            "show;shows;tv show;tv shows;tv series;tv;series;serie;series tv;serie tv;serie televisee;feuilleton;miniseries;mini series;mini serie;minisérie;binge;to binge;电视剧;剧;剧集;连续剧;电视;系列剧;追剧;迷你剧",
        )

        // Length
        val long = { _: Int -> Wish(length = WishLength.Long) }
        val short = { _: Int -> Wish(length = WishLength.Short) }
        add(Means(short, { _ -> Wish(minutes = Wish.atLeast(100)) }), "short;shorter;quick;brief;not too long;court;courte;courts;courtes;rapide;bref;短;简短;短一点;短点;短片;不长;时间短")
        add(Means(long, { _ -> Wish(minutes = Wish.atMost(120)) }), "long;longer;lengthy;longue;longs;longues;长;长一点;长点;长片;时间长")
        // "Not too long" is not the same as short
        add(Means({ _ -> Wish(minutes = Wish.atMost(120)) }, null), "not too long;not very long;not long;pas trop long;pas trop longue;pas trop longs;pas trop longues;pas long;pas longue;pas tres long;pas tres longue;不太长;别太长;不要太长;不长;不那么长;不要很长")
        add(of(Wish(length = WishLength.Normal)), "normal length;average length;medium length;duree normale;longueur normale;不长不短;时长正常;正常长度")

        // Period, decades and years are read as numbers
        add(Means({ _ -> Wish(years = Wish.before(OLD)) }, { _ -> Wish(years = Wish.since(2000)) }), "old;older;oldie;oldies;classic;classics;vintage;old school;retro;vieux;vieil;vieille;vieilles;ancien;ancienne;anciens;classique;classiques;老;老片;老电影;经典;经典老片;经典片;怀旧;复古")
        add(Means({ year -> Wish(years = year - 3..year) }, { year -> Wish(years = Wish.before(year - 9)) }), "recent;recently;new;newer;newest;latest;modern;this year s;recente;recents;recentes;nouveau;nouvel;nouvelle;nouveaux;nouvelles;moderne;dernier;derniere;derniers;最近;最近的;新;新片;最新;近期;近年;近几年;新出")

        // Languages and countries
        add(language("zh", "cn"), "chinese;china;chinois;chinoise;chinoises;chine;中国;中文;国产;国产片;华语;华语片;国语;普通话;大陆;内地")
        add(language("zh"), "mandarin")
        add(of(Wish(languages = setOf("zh", "cn"), movie = false)), "国产剧;国剧;大陆剧;c drama;c dramas;cdrama;cdramas")
        add(language("cn"), "cantonese;hong kong;hongkong;cantonais;cantonaise;hongkongais;hongkongaise;粤语;香港;港片;香港电影")
        add(of(Wish(languages = setOf("cn"), movie = false)), "港剧;tvb")
        add(country("TW"), "taiwanese;taiwan;taiwanais;taiwanaise;台湾;台湾电影")
        add(of(Wish(country = "TW", movie = false)), "台剧;台湾剧")
        add(language("ja"), "japanese;japan;japonais;japonaise;japonaises;japon;日本;日语;日本电影;日影")
        add(of(Wish(languages = setOf("ja"), movie = false)), "日剧;j drama;jdrama;日本电视剧")
        add(of(Wish(languages = setOf("ja"), genres = setOf(16)), Wish(withoutGenres = setOf(16))), "anime;animes;manga;mangas;动漫;日漫;番剧;番;二次元;日本动画")
        add(language("ko"), "korean;korea;south korean;coreen;coreenne;coreens;coreennes;coree;韩国;韩语;韩国电影;韩影;韩片")
        add(of(Wish(languages = setOf("ko"), movie = false)), "k drama;k dramas;kdrama;kdramas;drama coreen;dramas coreens;korean drama;korean dramas;韩剧;韩国电视剧")
        add(language("fr"), "french;france;francais;francaise;francaises;法国;法语;法国电影")
        add(language("en"), "english;in english;anglais;anglaise;en anglais;英语;英文")
        add(country("GB"), "british;uk;england;britannique;britanniques;royaume uni;英国;英国电影")
        add(of(Wish(country = "GB", movie = false)), "英剧;英国剧")
        add(country("US"), "american;usa;hollywood;americain;americaine;americains;americaines;etats unis;美国;好莱坞;美国电影")
        add(of(Wish(country = "US", movie = false)), "美剧;美国剧")
        add(language("es"), "spanish;spain;latin american;mexican;espagnol;espagnole;espagnols;espagne;mexicain;mexicaine;西班牙;西班牙语")
        add(language("it"), "italian;italy;italien;italienne;italiens;italie;意大利;意大利语")
        add(language("de"), "german;germany;allemand;allemande;allemands;allemagne;德国;德语")
        add(country("IN"), "indian;india;bollywood;indien;indienne;indiens;inde;印度;宝莱坞;印度电影")
        add(language("hi"), "hindi;印地语")
        add(language("tr"), "turkish;turkey;turc;turque;turcs;turquie;土耳其")
        add(language("pt"), "portuguese;brazilian;brazil;portugal;portugais;portugaise;bresilien;bresilienne;bresil;葡萄牙;巴西")
        add(language("ru"), "russian;russia;russe;russes;russie;俄罗斯;俄国;俄语")
        add(language("ar"), "arabic;arab;egyptian;arabe;arabes;egyptien;阿拉伯")
        add(language("th"), "thai;thailand;thailandais;thailandaise;thailande;泰国;泰语;泰剧")
        add(language("sv", "da", "no", "fi"), "scandinavian;nordic;scandinave;scandinaves;nordique;北欧")
        add(language("da"), "danish;danois;danoise;丹麦")
        add(language("sv"), "swedish;suedois;suedoise;瑞典")
        add(language("no"), "norwegian;norvegien;norvegienne;挪威")
        add(language("pl"), "polish;polonais;polonaise;波兰")
        add(language("fa"), "iranian;persian;iranien;iranienne;伊朗")
        add(language("zh", "cn", "ja", "ko", "th"), "asian;asia;asiatique;asiatiques;asie;亚洲")

        byStart = all.entries.groupBy({ it.key.first() }, { it.key to it.value }).mapValues { (_, list) -> list.sortedByDescending { it.first.size } }
    }
}
